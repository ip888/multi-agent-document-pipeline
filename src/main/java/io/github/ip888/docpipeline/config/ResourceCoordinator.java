package io.github.ip888.docpipeline.config;

import java.util.*;

/**
 * Non-blocking, process-local resource admission. One shared instance must be
 * used by all stage executors. No queue is kept here: deferred work remains in
 * durable storage. A reservation is held until physical work has stopped,
 * even if its durable lease expires. This class alone does not enforce
 * cross-process quotas, call timeouts, or wire model/API clients.
 */
public final class ResourceCoordinator {
    public enum Reason { GRANTED, WINDOW, STAGE_LIMIT, RESOURCE_LIMIT, RATE_LIMIT, CLOSED }
    public record Admission(Lease lease, Reason reason, String resource) {}
    public record RequestAdmission(RequestPermit permit, Reason reason) {}
    public record Snapshot(int window, int activeStages, Map<String, Integer> stageActive,
                           Map<String, Integer> reserved, Map<Reason, Long> deferrals) {}
    /** Local permit observations, not provider execution or token telemetry.
     * Percentiles cover at most the last 128 closed permits per resource. */
    public record RequestStats(int active, int peakActive, long started, long closed,
                               int sampleCount, long p50HoldNanos, long p95HoldNanos) {}

    private final WorkflowConfig config;
    private final int maxWindow;
    private int window;
    private int active;
    private final Map<String, Integer> stageActive = new HashMap<>();
    private final Map<String, Integer> reserved = new HashMap<>();
    private final Map<String, Bucket> buckets = new HashMap<>();
    private final Map<String, PermitMetrics> metrics = new HashMap<>();
    private final EnumMap<Reason, Long> deferrals = new EnumMap<>(Reason.class);

    public ResourceCoordinator(WorkflowConfig config, WorkflowConfig.DeploymentPolicy policy) {
        config.validate(policy);
        this.config = config;
        maxWindow = Math.min(config.maxWorkers(), config.dispatchWindow());
        window = Math.min(1, maxWindow);
        config.steps().keySet().forEach(s -> stageActive.put(s, 0));
        config.resources().forEach((r, budget) -> {
            reserved.put(r, 0);
            buckets.put(r, new Bucket(budget));
            metrics.put(r, new PermitMetrics());
        });
    }

    /** A controller may shrink to zero (pause) without revoking in-flight work. */
    public synchronized void setWindow(int value) {
        if (value < 0 || value > maxWindow) throw new IllegalArgumentException("window outside configured bounds");
        window = value;
    }

    public synchronized Admission tryAcquire(String stage) {
        var step = config.steps().get(stage);
        if (step == null) throw new IllegalArgumentException("unknown stage");
        if (active >= window) return defer(Reason.WINDOW, null);
        if (stageActive.get(stage) >= step.parallelism()) return defer(Reason.STAGE_LIMIT, null);
        // Check every resource before mutating any. Never hold one permit
        // while waiting for another.
        for (var entry : new TreeMap<>(step.permits()).entrySet()) {
            String r = entry.getKey();
            if (reserved.get(r) + entry.getValue() > config.resources().get(r).concurrency())
                return defer(Reason.RESOURCE_LIMIT, r);
        }
        step.permits().forEach((r, count) -> reserved.merge(r, count, Integer::sum));
        stageActive.merge(stage, 1, Integer::sum);
        active++;
        return new Admission(new Lease(stage, step.permits()), Reason.GRANTED, null);
    }

    private Admission defer(Reason reason, String resource) {
        count(reason);
        return new Admission(null, reason, resource);
    }

    private void count(Reason reason) {
        deferrals.merge(reason, 1L, (a, b) -> a == Long.MAX_VALUE ? a : a + b);
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(window, active, Map.copyOf(stageActive),
                            Map.copyOf(reserved), Map.copyOf(deferrals));
    }

    public synchronized Map<String, RequestStats> requestSnapshot() {
        Map<String, RequestStats> result = new HashMap<>();
        metrics.forEach((resource, metric) -> result.put(resource, metric.snapshot()));
        return Map.copyOf(result);
    }

    /**
     * Lease represents physical execution, NOT a PostgreSQL fencing token.
     * Close only after stage work stops; closing with in-flight requests
     * defers release until every request permit is closed.
     */
    public final class Lease implements AutoCloseable {
        private final String stage;
        private final Map<String, Integer> limits;
        private final Map<String, Integer> requests = new HashMap<>();
        private int inFlight;
        private boolean closing;
        private boolean released;

        private Lease(String stage, Map<String, Integer> limits) {
            this.stage = stage;
            this.limits = limits;
        }

        /**
         * Call immediately before each real outbound request, including retries.
         * Denial requires defer/retry via the caller; no sleeping or hidden queue.
         * Caller MUST close the permit after transport completion/cancellation.
         */
        /** Resolve model aliases through the validated configuration, not a
         * caller-selected physical resource. Only models declared for the stage
         * may be used. This still requires wiring to the actual transport. */
        public RequestAdmission tryStartModelRequest(String model) {
            if (!config.steps().get(stage).models().contains(model))
                throw new IllegalArgumentException("model not declared for stage");
            return tryStartRequest(config.models().get(model).resource());
        }

        public RequestAdmission tryStartRequest(String resource) {
            synchronized (ResourceCoordinator.this) {
                Integer limit = limits.get(resource);
                if (limit == null) throw new IllegalArgumentException("resource not reserved by stage");
                if (closing) return new RequestAdmission(null, Reason.CLOSED);
                if (requests.getOrDefault(resource, 0) >= limit) {
                    count(Reason.RESOURCE_LIMIT);
                    return new RequestAdmission(null, Reason.RESOURCE_LIMIT);
                }
                if (!buckets.get(resource).take()) {
                    count(Reason.RATE_LIMIT);
                    return new RequestAdmission(null, Reason.RATE_LIMIT);
                }
                requests.merge(resource, 1, Integer::sum);
                inFlight++;
                metrics.get(resource).started();
                return new RequestAdmission(new RequestPermit(this, resource), Reason.GRANTED);
            }
        }

        @Override public void close() {
            synchronized (ResourceCoordinator.this) {
                closing = true;
                releaseIfDrained();
            }
        }

        private void releaseIfDrained() {
            if (!closing || released || inFlight != 0) return;
            released = true;
            limits.forEach((r, count) -> reserved.merge(r, -count, Integer::sum));
            stageActive.merge(stage, -1, Integer::sum);
            active--;
        }
    }

    public final class RequestPermit implements AutoCloseable {
        private final Lease lease;
        private final String resource;
        private final long startedAt = System.nanoTime();
        private boolean closed;

        private RequestPermit(Lease lease, String resource) {
            this.lease = lease;
            this.resource = resource;
        }

        @Override public void close() {
            synchronized (ResourceCoordinator.this) {
                if (closed) return;
                closed = true;
                lease.requests.merge(resource, -1, Integer::sum);
                lease.inFlight--;
                metrics.get(resource).closed(Math.max(0L, System.nanoTime() - startedAt));
                lease.releaseIfDrained();
            }
        }
    }

    /** All access is under the coordinator monitor. No unbounded request history. */
    private static final class PermitMetrics {
        private final long[] recent = new long[128];
        private int next, size, active, peak;
        private long started, closed;

        void started() {
            active++;
            peak = Math.max(peak, active);
            if (started != Long.MAX_VALUE) started++;
        }

        void closed(long nanos) {
            active--;
            if (closed != Long.MAX_VALUE) closed++;
            recent[next] = nanos;
            next = (next + 1) % recent.length;
            size = Math.min(size + 1, recent.length);
        }

        RequestStats snapshot() {
            long[] sorted = Arrays.copyOf(recent, size);
            Arrays.sort(sorted);
            return new RequestStats(active, peak, started, closed, size,
                    percentile(sorted, 50), percentile(sorted, 95));
        }

        private static long percentile(long[] values, int percentile) {
            if (values.length == 0) return 0L;
            return values[(values.length * percentile + 99) / 100 - 1];
        }
    }

    /** Shared token bucket per configured physical resource, not per worker. */
    private static final class Bucket {
        private final int burst;
        private final double perNano;
        private double tokens;
        private long last = System.nanoTime();

        Bucket(WorkflowConfig.Budget budget) {
            burst = budget.burst();
            tokens = burst;
            perNano = budget.requestsPerMinute() / 60_000_000_000.0;
        }

        boolean take() {
            long now = System.nanoTime();
            long elapsed = now - last;
            if (elapsed > 0) {
                tokens = Math.min(burst, tokens + elapsed * perNano);
                last = now;
            }
            if (tokens < 1.0) return false;
            tokens -= 1.0;
            return true;
        }
    }
}
