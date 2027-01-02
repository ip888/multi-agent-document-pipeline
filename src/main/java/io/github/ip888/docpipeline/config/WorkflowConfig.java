package io.github.ip888.docpipeline.config;

import java.net.URI;
import java.util.*;

/**
 * Versioned workflow configuration contract. Validation is pure and never connects
 * to a provider or resolves a secret. Supply pool identities, resource ceilings
 * and available backends from trusted deployment policy, never from the workflow.
 * Different approved endpoint aliases may map to the same physical pool.
 * This is a preflight contract, not yet a YAML binder or runtime scheduler.
 */
public record WorkflowConfig(int version, String inputSchema, Backend backend,
        int maxWorkers, int dispatchWindow, Map<String, Budget> resources,
        Map<String, Model> models, Map<String, Step> steps) {

    public enum Backend { LOCAL, NANOVM }
    public enum Kind { CHAT, EMBEDDING }
    public record Budget(int concurrency, int requestsPerMinute, int burst,
                         int timeoutMillis, int retries) {}
    public record Model(Kind kind, String provider, String model, URI endpoint,
                        String secretRef, String resource, int maxTokens) {}
    public record Step(String inputSchema, String outputSchema, Set<String> dependsOn,
                       Set<String> models, Map<String, Integer> permits, int parallelism) {
        public Step {
            dependsOn = Set.copyOf(dependsOn);
            models = Set.copyOf(models);
            permits = Map.copyOf(permits);
        }
    }
    /** Deployment operator assigns physical pool IDs; URI equality is not a
     * discovery mechanism. The runtime must enforce ceilings across workflows. */
    public record DeploymentPolicy(Map<URI, String> inferencePools,
            Map<String, Budget> resourceCeilings, Set<Backend> availableBackends) {
        public DeploymentPolicy {
            inferencePools = Map.copyOf(inferencePools);
            resourceCeilings = Map.copyOf(resourceCeilings);
            availableBackends = Set.copyOf(availableBackends);
            for (var entry : inferencePools.entrySet()) {
                require(safeEndpoint(entry.getKey()) && id(entry.getValue())
                        && resourceCeilings.containsKey(entry.getValue()),
                        "deployment policy: invalid endpoint or unmapped pool ceiling");
            }
        }
    }

    public record Preflight(Map<String, Long> upperBoundDemand, List<String> warnings) {
        public Preflight {
            upperBoundDemand = Map.copyOf(upperBoundDemand);
            warnings = List.copyOf(warnings);
        }
    }

    public WorkflowConfig {
        resources = Map.copyOf(resources);
        models = Map.copyOf(models);
        steps = Map.copyOf(steps);
    }

    public Preflight validate(DeploymentPolicy policy) {
        Objects.requireNonNull(policy, "deployment policy required");
        require(version == 1, "version: expected 1");
        require(id(inputSchema), "inputSchema: invalid identifier");
        require(backend != null && policy.availableBackends.contains(backend), "backend: unavailable");
        require(maxWorkers >= 1 && maxWorkers <= 256, "maxWorkers: expected 1..256");
        require(dispatchWindow >= 1 && dispatchWindow <= 256, "dispatchWindow: expected 1..256");
        require(!resources.isEmpty() && resources.size() <= 64, "resources: expected 1..64 entries");
        require(models.size() <= 64, "models: at most 64 entries");
        require(!steps.isEmpty() && steps.size() <= 128, "steps: expected 1..128 entries");

        resources.forEach((name, b) -> {
            require(id(name), "resource: invalid identifier");
            require(b.concurrency >= 1 && b.concurrency <= 256, "resource " + name + ": concurrency 1..256");
            require(b.requestsPerMinute >= 1 && b.requestsPerMinute <= 1_000_000,
                    "resource " + name + ": requestsPerMinute 1..1000000");
            require(b.burst >= 1 && b.burst <= b.requestsPerMinute, "resource " + name + ": invalid burst");
            require(b.timeoutMillis >= 1 && b.timeoutMillis <= 900_000, "resource " + name + ": timeoutMillis 1..900000");
            require(b.retries >= 0 && b.retries <= 5, "resource " + name + ": retries 0..5");
            Budget ceiling = policy.resourceCeilings.get(name);
            require(ceiling != null, "resource " + name + ": not authorized by deployment policy");
            require(b.concurrency <= ceiling.concurrency
                    && b.requestsPerMinute <= ceiling.requestsPerMinute && b.burst <= ceiling.burst
                    && b.timeoutMillis <= ceiling.timeoutMillis && b.retries <= ceiling.retries,
                    "resource " + name + ": exceeds deployment ceiling");
        });
        models.forEach((name, m) -> {
            require(id(name) && id(m.provider) && m.kind != null && m.model != null
                    && m.model.matches("[A-Za-z0-9._:/-]{1,128}"), "model: invalid identifier or type");
            require(safeEndpoint(m.endpoint) && policy.inferencePools.containsKey(m.endpoint),
                    "model " + name + ": endpoint not allowed by deployment policy");
            require(policy.inferencePools.get(m.endpoint).equals(m.resource),
                    "model " + name + ": resource must match deployment-assigned inference pool");
            require(m.secretRef == null || m.secretRef.matches("env:[A-Z_][A-Z0-9_]{0,127}"),
                    "model " + name + ": only env:NAME secret references supported");
            require(resources.containsKey(m.resource), "model " + name + ": unknown resource");
            require(m.maxTokens >= 1 && m.maxTokens <= 1_048_576, "model " + name + ": invalid token limit");
        });

        Map<String, Integer> degree = new HashMap<>();
        Map<String, List<String>> outgoing = new HashMap<>();
        Map<String, Long> demand = new TreeMap<>();
        for (var entry : steps.entrySet()) {
            String name = entry.getKey();
            Step s = entry.getValue();
            require(id(name) && id(s.inputSchema) && id(s.outputSchema), "step: invalid identifier or schema");
            require(s.parallelism >= 1 && s.parallelism <= maxWorkers, "step " + name + ": invalid parallelism");
            require(s.dependsOn.size() <= 32 && s.models.size() <= 16 && s.permits.size() <= 64,
                    "step " + name + ": dependency/model/resource fan-in exceeded");
            require(!s.permits.isEmpty(), "step " + name + ": explicit resource permits required");
            if (s.dependsOn.isEmpty()) {
                require(inputSchema.equals(s.inputSchema), "step " + name + ": root input schema mismatch");
            }
            for (String dep : s.dependsOn) {
                Step prior = steps.get(dep);
                require(prior != null, "step " + name + ": unknown dependency");
                require(prior.outputSchema.equals(s.inputSchema), "step " + name + ": incompatible edge schema");
                List<String> children = outgoing.computeIfAbsent(dep, k -> new ArrayList<>());
                children.add(name);
                require(children.size() <= 32, "step " + dep + ": fan-out exceeds 32");
            }
            degree.put(name, s.dependsOn.size());
            for (String model : s.models) {
                Model m = models.get(model);
                require(m != null, "step " + name + ": unknown model");
                require(s.permits.getOrDefault(m.resource, 0) > 0, "step " + name + ": missing model resource permit");
            }
            s.permits.forEach((resource, cost) -> {
                Budget b = resources.get(resource);
                require(b != null, "step " + name + ": unknown resource");
                require(cost >= 1 && cost <= b.concurrency, "step " + name + ": impossible per-task resource demand");
                demand.merge(resource, (long) cost * s.parallelism, Long::sum);
            });
        }
        ArrayDeque<String> ready = new ArrayDeque<>();
        degree.forEach((name, count) -> { if (count == 0) ready.add(name); });
        int visited = 0;
        while (!ready.isEmpty()) {
            String name = ready.removeFirst();
            visited++;
            for (String child : outgoing.getOrDefault(name, List.of())) {
                if (degree.merge(child, -1, Integer::sum) == 0) ready.add(child);
            }
        }
        require(visited == steps.size(), "steps: cycle detected; bounded reflection not supported by this contract yet");

        List<String> warnings = new ArrayList<>();
        demand.forEach((name, count) -> {
            if (count > resources.get(name).concurrency)
                warnings.add("resource " + name + ": configured upper-bound demand " + count
                        + " exceeds shared capacity " + resources.get(name).concurrency
                        + "; dispatcher must defer excess work");
        });
        return new Preflight(demand, warnings);
    }

    private static boolean id(String value) {
        return value != null && value.matches("[A-Za-z][A-Za-z0-9._-]{0,127}");
    }

    private static boolean safeEndpoint(URI uri) {
        if (uri == null || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535) return false;
        return "https".equals(uri.getScheme()) || ("http".equals(uri.getScheme())
                && Set.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost()));
    }

    private static void require(boolean condition, String error) {
        if (!condition) throw new IllegalArgumentException(error);
    }
}
