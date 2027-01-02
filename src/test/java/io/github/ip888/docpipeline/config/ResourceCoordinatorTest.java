package io.github.ip888.docpipeline.config;

import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.ip888.docpipeline.config.WorkflowConfig.*;
import static io.github.ip888.docpipeline.config.ResourceCoordinator.Reason.*;

class ResourceCoordinatorTest {
    private static final URI LOCAL = URI.create("http://127.0.0.1:11434");

    private static ResourceCoordinator coordinator() {
        var resources = Map.of(
                "llm", new Budget(2, 1, 1, 120000, 2),
                "db", new Budget(3, 600, 4, 1000, 1),
                "disk", new Budget(1, 600, 4, 1000, 1));
        var models = Map.of("chat", new Model(Kind.CHAT, "ollama",
                "qwen3.5:4b", LOCAL, null, "llm", 1024));
        var ai = new Step("document.v1", "analysis.v1", Set.of(), Set.of("chat"),
                Map.of("llm", 1, "db", 1), 2);
        var parse = new Step("document.v1", "text.v1", Set.of(), Set.of(),
                Map.of("disk", 1), 1);
        var c = new WorkflowConfig(1, "document.v1", Backend.LOCAL, 4, 8,
                resources, models, Map.of("analyze", ai, "review", ai, "parse", parse));
        return new ResourceCoordinator(c, new DeploymentPolicy(Map.of(LOCAL, "llm"), resources, Set.of(Backend.LOCAL)));
    }

    @Test void deploymentAliasesSharePhysicalReservationsAndRejectUndeclaredModel() {
        var alias = URI.create("http://localhost:11434");
        var budgets = Map.of("pool", new Budget(2, 600, 4, 120000, 1),
                             "other", new Budget(1, 600, 4, 120000, 1));
        var other = URI.create("http://localhost:11435");
        var models = Map.of(
                "chat", new Model(Kind.CHAT, "ollama", "qwen3.5:4b", LOCAL, null, "pool", 1024),
                "embed", new Model(Kind.EMBEDDING, "ollama", "nomic-embed-text", alias, null, "pool", 1024),
                "independent", new Model(Kind.CHAT, "ollama", "qwen3.5:4b", other, null, "other", 1024));
        var steps = Map.of(
                "analyze", new Step("doc.v1", "out.v1", Set.of(), Set.of("chat"), Map.of("pool", 1), 2),
                "index", new Step("doc.v1", "out.v1", Set.of(), Set.of("embed"), Map.of("pool", 1), 2),
                "separate", new Step("doc.v1", "out.v1", Set.of(), Set.of("independent"), Map.of("other", 1), 1));
        var config = new WorkflowConfig(1, "doc.v1", Backend.LOCAL, 4, 4, budgets, models, steps);
        var policy = new DeploymentPolicy(Map.of(LOCAL, "pool", alias, "pool", other, "other"),
                                          budgets, Set.of(Backend.LOCAL));
        var c = new ResourceCoordinator(config, policy);
        c.setWindow(4);
        var a = c.tryAcquire("analyze").lease();
        var b = c.tryAcquire("index").lease();
        assertNotNull(a);
        assertNotNull(b);
        assertEquals(RESOURCE_LIMIT, c.tryAcquire("analyze").reason());
        assertEquals(RESOURCE_LIMIT, c.tryAcquire("index").reason());
        assertThrows(IllegalArgumentException.class, () -> a.tryStartModelRequest("embed"));
        try (var separate = c.tryAcquire("separate").lease()) {
            assertNotNull(separate);
            var independent = separate.tryStartModelRequest("independent");
            assertEquals(GRANTED, independent.reason());
            independent.permit().close();
            var chat = a.tryStartModelRequest("chat");
            var embed = b.tryStartModelRequest("embed");
            assertEquals(GRANTED, chat.reason());
            assertEquals(GRANTED, embed.reason());
            a.close();
            assertEquals(2, c.snapshot().reserved().get("pool").intValue());
            chat.permit().close();
            chat.permit().close();
            try (var resumed = c.tryAcquire("analyze").lease()) {
                assertNotNull(resumed);
            }
            embed.permit().close();
            b.close();
        }
        assertEquals(0, c.snapshot().activeStages());
        assertTrue(c.snapshot().reserved().values().stream().allMatch(v -> v == 0));
    }

    @Test void independentStagesShareResourceAndDenialIsAtomic() {
        var c = coordinator();
        c.setWindow(4);
        try (var a = c.tryAcquire("analyze").lease(); var b = c.tryAcquire("review").lease()) {
            assertNotNull(a);
            assertNotNull(b);
            var denial = c.tryAcquire("review");
            assertEquals(RESOURCE_LIMIT, denial.reason());
            assertEquals("llm", denial.resource());
            assertEquals(2, c.snapshot().reserved().get("db").intValue());
            try (var p = c.tryAcquire("parse").lease()) {
                assertNotNull(p);
                assertEquals(3, c.snapshot().activeStages());
            }
        }
        assertEquals(0, c.snapshot().activeStages());
        assertTrue(c.snapshot().reserved().values().stream().allMatch(v -> v == 0));
    }

    @Test void shrinkingAndPausingWindowDrainsWithoutRevoking() {
        var c = coordinator();
        c.setWindow(4);
        var a = c.tryAcquire("analyze").lease();
        var b = c.tryAcquire("review").lease();
        assertNotNull(a);
        assertNotNull(b);
        c.setWindow(1);
        assertEquals(WINDOW, c.tryAcquire("parse").reason());
        a.close();
        assertEquals(WINDOW, c.tryAcquire("parse").reason());
        c.setWindow(0);
        b.close();
        assertEquals(WINDOW, c.tryAcquire("parse").reason());
        c.setWindow(1);
        try (var p = c.tryAcquire("parse").lease()) { assertNotNull(p); }
        assertThrows(IllegalArgumentException.class, () -> c.setWindow(5));
        assertEquals(0, c.snapshot().activeStages());
    }

    @Test void physicalReservationOutlivesClosingStageAndRateBudgetIsShared() {
        var c = coordinator();
        c.setWindow(2);
        var a = c.tryAcquire("analyze").lease();
        var b = c.tryAcquire("review").lease();
        assertNotNull(a);
        assertNotNull(b);
        var request = a.tryStartRequest("llm");
        assertEquals(GRANTED, request.reason());
        assertEquals(RESOURCE_LIMIT, a.tryStartRequest("llm").reason());
        assertEquals(RATE_LIMIT, b.tryStartRequest("llm").reason());
        a.close();
        assertEquals(CLOSED, a.tryStartRequest("llm").reason());
        assertEquals(2, c.snapshot().reserved().get("llm").intValue());
        assertEquals(WINDOW, c.tryAcquire("parse").reason());
        request.permit().close();
        request.permit().close();
        a.close();
        assertEquals(1, c.snapshot().reserved().get("llm").intValue());
        assertThrows(IllegalArgumentException.class, () -> b.tryStartRequest("disk"));
        b.close();
        assertEquals(0, c.snapshot().activeStages());
    }

    @Test void exceptionReleasesRealCoordinatorReservation() {
        var c = coordinator();
        assertThrows(IllegalStateException.class, () -> {
            try (var a = c.tryAcquire("analyze").lease()) {
                assertNotNull(a);
                throw new IllegalStateException("abort local work");
            }
        });
        assertEquals(0, c.snapshot().activeStages());
        try (var p = c.tryAcquire("parse").lease()) { assertNotNull(p); }
    }

    @Test void competingRealThreadsCannotOversubscribeSharedBudget() throws Exception {
        var c = coordinator();
        c.setWindow(4);
        var start = new CountDownLatch(1);
        var attempted = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(4);
        var futures = new ArrayList<Future<Boolean>>();
        try {
            for (int i = 0; i < 4; i++) {
                String stage = i % 2 == 0 ? "analyze" : "review";
                futures.add(pool.submit(() -> {
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    var admission = c.tryAcquire(stage);
                    try (var lease = admission.lease()) {
                        attempted.countDown();
                        if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
                        return lease != null;
                    }
                }));
            }
            start.countDown();
            assertTrue(attempted.await(10, TimeUnit.SECONDS));
            assertEquals(2, c.snapshot().activeStages());
            assertEquals(2, c.snapshot().reserved().get("llm").intValue());
            assertEquals(2L, c.snapshot().deferrals().get(RESOURCE_LIMIT).longValue());
            release.countDown();
            int admitted = 0;
            for (var future : futures) if (future.get(10, TimeUnit.SECONDS)) admitted++;
            assertEquals(2, admitted);
            assertEquals(0, c.snapshot().activeStages());
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test void permitTelemetryIsBoundedAndDuplicateCloseDoesNotCountAgain() {
        var resources = Map.of("disk", new Budget(1, 1000, 256, 1000, 0));
        var step = new Step("doc.v1", "out.v1", Set.of(), Set.of(), Map.of("disk", 1), 1);
        var config = new WorkflowConfig(1, "doc.v1", Backend.LOCAL, 1, 1,
                resources, Map.of(), Map.of("parse", step));
        var c = new ResourceCoordinator(config,
                new DeploymentPolicy(Map.of(), resources, Set.of(Backend.LOCAL)));
        for (int i = 0; i < 140; i++) {
            try (var lease = c.tryAcquire("parse").lease()) {
                assertNotNull(lease);
                var request = lease.tryStartRequest("disk");
                assertEquals(GRANTED, request.reason());
                assertEquals(1, c.requestSnapshot().get("disk").active());
                assertEquals(RESOURCE_LIMIT, lease.tryStartRequest("disk").reason());
                request.permit().close();
                request.permit().close();
            }
        }
        var stats = c.requestSnapshot().get("disk");
        assertEquals(0, stats.active());
        assertEquals(1, stats.peakActive());
        assertEquals(140L, stats.started());
        assertEquals(140L, stats.closed());
        assertEquals(128, stats.sampleCount());
        assertTrue(stats.p95HoldNanos() >= stats.p50HoldNanos());
        assertEquals(140L, c.snapshot().deferrals().get(RESOURCE_LIMIT).longValue());
    }
}
