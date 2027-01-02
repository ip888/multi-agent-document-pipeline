package io.github.ip888.docpipeline.rag;

import io.github.ip888.docpipeline.DocumentPipelineApplication;
import io.github.ip888.docpipeline.document.DocumentRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.Set;
import java.util.concurrent.*;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import io.github.ip888.docpipeline.config.ResourceCoordinator;
import io.github.ip888.docpipeline.config.WorkflowConfig;
import static io.github.ip888.docpipeline.config.WorkflowConfig.*;
import static io.github.ip888.docpipeline.config.ResourceCoordinator.Reason.*;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Integration test against the real local pgvector and Ollama (nomic-embed-text).
 * Requires: brew services start postgresql@17, ollama running.
 */
@SpringBootTest(classes = DocumentPipelineApplication.class)
public class DocumentIndexIT {

    @Autowired
    DocumentIndex documentIndex;

    @Autowired
    VectorStore vectorStore;

    @Autowired ChatModel chatModel;
    @Autowired EmbeddingModel embeddingModel;
    @Value("${spring.ai.ollama.base-url:http://localhost:11434}")
    String ollamaBaseUrl;

    private final String catId = UUID.randomUUID().toString();
    private final String invoiceId = UUID.randomUUID().toString();

    @AfterEach
    void cleanUp() {
        vectorStore.delete(List.of(catId, invoiceId));
    }

    @Test
    void indexesChunksAndFindsMostRelevantOneWithMetadata() {
        documentIndex.index(List.of(
                new DocumentRecord(catId, "TEXT", "cats.txt", "Cats",
                        "Cats are small domestic animals that purr and chase mice.",
                        Map.of("topic", "animals")),
                new DocumentRecord(invoiceId, "TEXT", "invoice.txt", "Invoice",
                        "Invoice total amount due is 250 EUR, payable by bank transfer.",
                        Map.of("topic", "billing"))));

        List<Document> results = documentIndex.search("how much do I have to pay?", 2);

        assertTrue(results.size() >= 1);
        Document top = results.get(0);
        assertEquals(invoiceId, top.getId());
        assertEquals("billing", top.getMetadata().get("topic"));
        assertTrue(top.getText().contains("250 EUR"));
    }

    /**
     * Four actual Spring AI calls through one local coordinator in two waves.
     * Ollama may queue internally (CI OLLAMA_NUM_PARALLEL=1); the observed
     * maximum is admitted client requests, not simultaneous physical inference.
     * No retries, and a transport exception stops the test before more work.
     */
    @Test
    void realChatAndEmbeddingShareTwoClientPermits() throws Exception {
        URI local = URI.create("http://127.0.0.1:11434");
        URI alias = URI.create("http://localhost:11434");
        assertTrue(Set.of(local, alias).contains(URI.create(ollamaBaseUrl)),
                "this acceptance requires the disposable loopback Ollama endpoint");
        var budgets = Map.of("pool", new Budget(2, 60, 4, 180000, 0));
        var models = Map.of(
                "chat", new Model(Kind.CHAT, "ollama", "qwen3.5:4b", local, null, "pool", 128),
                "embed", new Model(Kind.EMBEDDING, "ollama", "nomic-embed-text", alias, null, "pool", 128));
        var steps = Map.of(
                "chatStep", new Step("doc.v1", "out.v1", Set.of(), Set.of("chat"), Map.of("pool", 1), 2),
                "embedStep", new Step("doc.v1", "out.v1", Set.of(), Set.of("embed"), Map.of("pool", 1), 2));
        var config = new WorkflowConfig(1, "doc.v1", Backend.LOCAL, 4, 4, budgets, models, steps);
        var coordinator = new ResourceCoordinator(config,
                new DeploymentPolicy(Map.of(local, "pool", alias, "pool"), budgets, Set.of(Backend.LOCAL)));
        coordinator.setWindow(4);
        var executor = Executors.newFixedThreadPool(2);
        try {
            for (int wave = 0; wave < 2; wave++) {
                var ready = new CountDownLatch(2);
                var start = new CountDownLatch(1);
                final int id = wave;
                Future<Boolean> chat = executor.submit(() -> realRequest(coordinator, "chatStep", "chat",
                        ready, start, () -> {
                            String answer = chatModel.call("Reply with the word OK. Synthetic probe " + id);
                            return answer != null && !answer.isBlank();
                        }));
                Future<Boolean> embed = executor.submit(() -> realRequest(coordinator, "embedStep", "embed",
                        ready, start, () -> {
                            float[] vector = embeddingModel.embed("Synthetic resource probe " + id);
                            if (vector == null || vector.length == 0) return false;
                            boolean nonzero = false;
                            for (float v : vector) {
                                if (!Float.isFinite(v)) return false;
                                nonzero |= v != 0f;
                            }
                            return nonzero;
                        }));
                try {
                    assertTrue(ready.await(15, TimeUnit.SECONDS), "both permits must be admitted");
                    assertEquals(2, coordinator.requestSnapshot().get("pool").active());
                    assertEquals(RESOURCE_LIMIT, coordinator.tryAcquire("chatStep").reason());
                    assertEquals(RESOURCE_LIMIT, coordinator.tryAcquire("embedStep").reason());
                    coordinator.setWindow(0);
                    assertEquals(WINDOW, coordinator.tryAcquire("chatStep").reason());
                } finally {
                    start.countDown();
                }
                assertTrue(chat.get(240, TimeUnit.SECONDS));
                assertTrue(embed.get(240, TimeUnit.SECONDS));
                assertEquals(0, coordinator.snapshot().activeStages());
                assertEquals(0, coordinator.requestSnapshot().get("pool").active());
                coordinator.setWindow(4);
            }
            var stats = coordinator.requestSnapshot().get("pool");
            assertEquals(4L, stats.started());
            assertEquals(4L, stats.closed());
            assertEquals(2, stats.peakActive());
            assertEquals(4, stats.sampleCount());
            assertTrue(stats.p50HoldNanos() > 0 && stats.p95HoldNanos() >= stats.p50HoldNanos());
            assertEquals(4L, coordinator.snapshot().deferrals().get(RESOURCE_LIMIT).longValue());
            System.out.printf("REAL_CLIENT_PERMITS started=%d closed=%d peak=%d p50_hold_ms=%.3f p95_hold_ms=%.3f%n",
                    stats.started(), stats.closed(), stats.peakActive(),
                    stats.p50HoldNanos() / 1e6, stats.p95HoldNanos() / 1e6);
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "client threads did not terminate");
        }
    }

    private static boolean realRequest(ResourceCoordinator coordinator, String stage, String model,
            CountDownLatch ready, CountDownLatch start, Callable<Boolean> call) throws Exception {
        var admission = coordinator.tryAcquire(stage);
        assertEquals(GRANTED, admission.reason());
        try (var lease = admission.lease()) {
            var request = lease.tryStartModelRequest(model);
            assertEquals(GRANTED, request.reason());
            ready.countDown();
            // A barrier timeout means no transport was invoked, so release is safe.
            boolean permitted;
            try {
                permitted = start.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                request.permit().close();
                throw e;
            }
            if (!permitted) {
                request.permit().close();
                throw new IllegalStateException("start timeout");
            }
            // Do not close on an uncertain transport failure or cancellation.
            // The failed integration runner is torn down; no subsequent wave.
            boolean result = call.call();
            request.permit().close();
            request.permit().close(); // closing twice must not duplicate metrics
            return result;
        }
    }
}
