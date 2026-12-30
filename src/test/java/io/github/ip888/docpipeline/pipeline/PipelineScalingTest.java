package io.github.ip888.docpipeline.pipeline;

import io.github.ip888.docpipeline.agent.*;
import io.github.ip888.docpipeline.document.DocumentRecord;
import io.github.ip888.docpipeline.notify.EmailNotifier;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Functional workload matrix, not a real-model or production benchmark. */
class PipelineScalingTest {
    private static final int WINDOW = 32;
    private static final int MODEL_LIMIT = 2;
    private static final Review APPROVED = new Review("synthetic review", true, List.of());

    private record Result(String id, UUID runId, Stage stage, String summary,
                          BigDecimal amount, String draft, long queueNanos, long elapsedNanos) {}

    @Test
    void workloadMatrix() throws Exception {
        for (int jobs : new int[] {50, 100, 1000}) {
            for (int workers : new int[] {1, 2, 4}) {
                runBatch(jobs, workers);
            }
        }
    }

    private static void runBatch(int jobs, int workers) throws Exception {
        var submitted = new ConcurrentHashMap<String, Long>();
        var entered = new ConcurrentHashMap<String, Long>();
        var completed = new LinkedBlockingQueue<Result>();
        var modelSlots = new Semaphore(MODEL_LIMIT, true);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var calls = new AtomicInteger();
        var ingestor = mock(IngestorAgent.class, withSettings().stubOnly());
        var analyst = mock(AnalystAgent.class, withSettings().stubOnly());
        var editor = mock(EditorAgent.class, withSettings().stubOnly());
        var notifier = mock(EmailNotifier.class, withSettings().stubOnly());
        var repository = mock(PipelineRunRepository.class, withSettings().stubOnly());

        when(ingestor.summarize(anyList())).thenAnswer(inv -> {
            List<DocumentRecord> docs = inv.getArgument(0);
            String id = docs.getFirst().id();
            entered.put(id, System.nanoTime());
            return model(modelSlots, active, peak, calls, () -> id);
        });
        when(analyst.analyze(anyString(), anyList(), anyList())).thenAnswer(inv -> {
            List<DocumentRecord> docs = inv.getArgument(1);
            var doc = docs.getFirst();
            var amount = new BigDecimal(doc.content());
            return model(modelSlots, active, peak, calls, () ->
                    new Analysis(List.of(new LineItem(doc.id(), BigDecimal.ONE, amount, amount)),
                            amount, amount, List.of()));
        });
        when(editor.review(anyList(), anyString())).thenAnswer(inv ->
                model(modelSlots, active, peak, calls, () -> APPROVED));
        when(editor.writeEmail(anyString(), anyString(), any())).thenAnswer(inv -> {
            String id = inv.getArgument(0);
            return model(modelSlots, active, peak, calls, () -> "synthetic:" + id);
        });
        when(notifier.send(anyString())).thenReturn(false); // no SMTP, even a local sink
        doAnswer(inv -> {
            PipelineRun run = inv.getArgument(0);
            String id = run.getDocuments().getFirst().id();
            long now = System.nanoTime();
            submitted.putIfAbsent(id, now);
            if (run.getStage().isTerminal()) {
                var amount = run.getAnalysis() == null ? null : run.getAnalysis().statedTotal();
                completed.add(new Result(id, run.getId(), run.getStage(), run.getSummary(),
                        amount, run.getEmailDraft(),
                        entered.getOrDefault(id, now) - submitted.get(id), now - submitted.get(id)));
            }
            return null;
        }).when(repository).save(any(PipelineRun.class));

        var expected = new HashMap<String, BigDecimal>();
        var seenIds = new HashSet<String>();
        var runIds = new HashSet<UUID>();
        var queueTimes = new ArrayList<Long>();
        var elapsedTimes = new ArrayList<Long>();
        var orchestrator = new PipelineOrchestrator(ingestor, analyst, editor,
                new ArithmeticCheck(), notifier, repository, workers, WINDOW);
        long start = System.nanoTime();
        try {
            // A finite producer window keeps admission below capacity. Overload is
            // tested separately; this intentionally measures accepted jobs only.
            for (int base = 0; base < jobs; base += WINDOW) {
                int end = Math.min(jobs, base + WINDOW);
                for (int i = base; i < end; i++) {
                    String id = "invoice-" + i;
                    BigDecimal amount = BigDecimal.valueOf(100L + i, 2);
                    expected.put(id, amount);
                    orchestrator.submit(List.of(new DocumentRecord(id, "synthetic", id,
                            id, amount.toPlainString(), Map.of("fixture", id))));
                }
                for (int i = base; i < end; i++) {
                    Result result = completed.poll(30, TimeUnit.SECONDS);
                    assertNotNull(result, "missing terminal result");
                    assertEquals(Stage.COMPLETED, result.stage());
                    assertTrue(seenIds.add(result.id()), "duplicate document completion");
                    assertTrue(runIds.add(result.runId()), "duplicate run ID");
                    assertEquals(result.id(), result.summary());
                    assertEquals(expected.get(result.id()), result.amount());
                    assertEquals("synthetic:" + result.id(), result.draft());
                    queueTimes.add(result.queueNanos());
                    elapsedTimes.add(result.elapsedNanos());
                }
            }
            double seconds = (System.nanoTime() - start) / 1e9;
            assertEquals(jobs, seenIds.size());
            assertEquals(jobs * 4, calls.get());
            assertTrue(peak.get() >= 1 && peak.get() <= Math.min(workers, MODEL_LIMIT));
            assertTrue(completed.isEmpty(), "unexpected extra terminal result");
            System.out.printf(Locale.ROOT,
                    "SYNTHETIC_MATRIX jobs=%d workers=%d simulated_model_limit=%d peak_model_calls=%d "
                    + "verified=%d elapsed_s=%.6f jobs_per_s=%.3f p95_queue_ms=%.3f p95_run_ms=%.3f%n",
                    jobs, workers, MODEL_LIMIT, peak.get(), seenIds.size(), seconds, jobs / seconds,
                    p95(queueTimes) / 1e6, p95(elapsedTimes) / 1e6);
        } finally {
            orchestrator.shutdown();
        }
    }

    private static <T> T model(Semaphore slots, AtomicInteger active,
                               AtomicInteger peak, AtomicInteger calls, Supplier<T> result)
            throws InterruptedException {
        slots.acquire();
        int count = active.incrementAndGet();
        peak.accumulateAndGet(count, Math::max);
        try {
            calls.incrementAndGet();
            Thread.sleep(1); // simulated latency, not token generation
            return result.get();
        } finally {
            active.decrementAndGet();
            slots.release();
        }
    }

    private static long p95(List<Long> values) {
        values.sort(Long::compare);
        return values.get((int) Math.ceil(values.size() * 0.95) - 1);
    }
}
