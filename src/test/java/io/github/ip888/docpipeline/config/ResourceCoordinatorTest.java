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
        return new ResourceCoordinator(c, Set.of(LOCAL), Set.of(Backend.LOCAL));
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
}
