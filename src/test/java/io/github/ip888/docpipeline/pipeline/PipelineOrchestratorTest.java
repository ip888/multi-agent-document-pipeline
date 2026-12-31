package io.github.ip888.docpipeline.pipeline;

import io.github.ip888.docpipeline.agent.Analysis;
import io.github.ip888.docpipeline.agent.AnalystAgent;
import io.github.ip888.docpipeline.agent.ArithmeticCheck;
import io.github.ip888.docpipeline.agent.EditorAgent;
import io.github.ip888.docpipeline.agent.IngestorAgent;
import io.github.ip888.docpipeline.agent.LineItem;
import io.github.ip888.docpipeline.agent.Review;
import io.github.ip888.docpipeline.document.DocumentRecord;
import io.github.ip888.docpipeline.notify.EmailNotifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PipelineOrchestratorTest {

    private static final List<DocumentRecord> DOCUMENTS = List.of();
    private static final Analysis ANALYSIS = new Analysis(
            List.of(new LineItem("VPS", BigDecimal.ONE, new BigDecimal("40.00"), new BigDecimal("40.00"))),
            new BigDecimal("40.00"), new BigDecimal("40.00"), List.of());
    private static final Review APPROVED = new Review("ok", true, List.of());
    private static final Review REJECTED = new Review("bad", false, List.of("Total is wrong"));

    private final IngestorAgent ingestor = mock(IngestorAgent.class);
    private final AnalystAgent analyst = mock(AnalystAgent.class);
    private final EditorAgent editor = mock(EditorAgent.class);
    private final EmailNotifier notifier = mock(EmailNotifier.class);
    private final PipelineRunRepository repository = mock(PipelineRunRepository.class);
    private final PipelineOrchestrator orchestrator =
            new PipelineOrchestrator(ingestor, analyst, editor, new ArithmeticCheck(), notifier, repository, 1, 5);

    @AfterEach
    void shutdown() {
        orchestrator.shutdown();
    }

    @BeforeEach
    void stubHappyPath() {
        when(ingestor.summarize(anyList())).thenReturn("summary");
        when(analyst.analyze(anyString(), anyList(), anyList())).thenReturn(ANALYSIS);
        when(editor.writeEmail(anyString(), anyString(), any())).thenReturn("Subject: Invoice\n\nBody");
        when(notifier.send(anyString())).thenReturn(true);
    }

    @Test
    void approvedOnFirstReviewCompletesWithoutRevisions() {
        when(editor.review(anyList(), anyString())).thenReturn(APPROVED);

        PipelineRun run = orchestrator.run(new PipelineRun(DOCUMENTS));

        assertEquals(Stage.COMPLETED, run.getStage());
        assertEquals(1, run.getReviews().size());
        assertEquals(0, run.getRevisions());
        assertEquals("summary", run.getSummary());
        assertTrue(run.isEmailSent());
        assertNull(run.getError());
        verify(repository, times(5)).save(run);
    }

    @Test
    void rejectedReviewSendsIssuesBackToAnalyst() {
        when(editor.review(anyList(), anyString())).thenReturn(REJECTED, APPROVED);

        PipelineRun run = orchestrator.run(new PipelineRun(DOCUMENTS));

        assertEquals(Stage.COMPLETED, run.getStage());
        assertEquals(List.of(REJECTED, APPROVED), run.getReviews());
        assertEquals(1, run.getRevisions());
        verify(analyst).analyze("summary", DOCUMENTS, List.of());
        verify(analyst).analyze("summary", DOCUMENTS, List.of("Total is wrong"));
    }

    @Test
    void reflectionLoopStopsAfterMaxRevisionsWithoutSendingEmail() {
        when(editor.review(anyList(), anyString())).thenReturn(REJECTED);

        PipelineRun run = orchestrator.run(new PipelineRun(DOCUMENTS));

        assertEquals(Stage.FAILED, run.getStage());
        assertEquals(Stage.REVIEW, run.getFailedStage());
        assertFalse(run.isEmailSent());
        assertNull(run.getEmailDraft());
        assertEquals(3, run.getReviews().size());
        assertEquals(2, run.getRevisions());
        verify(analyst, times(3)).analyze(anyString(), anyList(), anyList());
        verify(editor, never()).writeEmail(anyString(), anyString(), any());
        verify(notifier, never()).send(anyString());
    }

    @Test
    void agentFailureMarksRunFailedAndKeepsEarlierResults() {
        when(analyst.analyze(anyString(), anyList(), anyList())).thenThrow(new IllegalStateException("model timeout"));

        PipelineRun run = orchestrator.run(new PipelineRun(DOCUMENTS));

        assertEquals(Stage.FAILED, run.getStage());
        assertEquals(Stage.ANALYZE, run.getFailedStage());
        assertEquals("IllegalStateException: model timeout", run.getError());
        assertEquals("summary", run.getSummary());
        assertNull(run.getAnalysis());
        assertFalse(run.isEmailSent());
        verify(editor, never()).review(anyList(), anyString());
        verify(notifier, never()).send(anyString());
        verify(repository, times(2)).save(run);
    }

    @Test
    void submitSavesTheRunAndFinishesItInBackground() {
        when(editor.review(anyList(), anyString())).thenReturn(APPROVED);

        PipelineRun run = orchestrator.submit(DOCUMENTS);

        verify(notifier, timeout(2000)).send(anyString());
        verify(repository, timeout(2000).times(6)).save(run);
        assertEquals(Stage.COMPLETED, run.getStage());
    }
    @Test
    void boundedParallelExecutionRejectsWhenBothWorkersAndQueueAreFull() throws InterruptedException {
        var parallel = new PipelineOrchestrator(ingestor, analyst, editor, new ArithmeticCheck(),
                notifier, repository, 2, 1);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        when(ingestor.summarize(anyList())).thenAnswer(invocation -> {
            int count = active.incrementAndGet();
            peak.accumulateAndGet(count, Math::max);
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test release not received");
                }
                return "summary";
            } finally {
                active.decrementAndGet();
            }
        });
        when(editor.review(anyList(), anyString())).thenReturn(APPROVED);
        try {
            PipelineRun first = parallel.submit(DOCUMENTS);
            PipelineRun second = parallel.submit(DOCUMENTS);
            assertTrue(entered.await(5, TimeUnit.SECONDS), "two runs must overlap");
            PipelineRun queued = parallel.submit(DOCUMENTS);
            assertThrows(RejectedExecutionException.class, () -> parallel.submit(DOCUMENTS));
            assertEquals(2, peak.get());
            release.countDown();
            verify(repository, timeout(5000).times(6)).save(first);
            verify(repository, timeout(5000).times(6)).save(second);
            verify(repository, timeout(5000).times(6)).save(queued);
            verify(notifier, times(3)).send(anyString());
            assertEquals(2, peak.get());
        } finally {
            release.countDown();
            parallel.shutdown();
        }
    }

    @Test
    void invalidExecutionLimitsFailFast() {
        assertThrows(IllegalArgumentException.class, () -> new PipelineOrchestrator(
                ingestor, analyst, editor, new ArithmeticCheck(), notifier, repository, 0, 5));
        assertThrows(IllegalArgumentException.class, () -> new PipelineOrchestrator(
                ingestor, analyst, editor, new ArithmeticCheck(), notifier, repository, 2, 101));
    }

    @Test
    void sourceMismatchCannotBeApprovedByModelEvenWhenTotalsAgree() {
        var documents = List.of(new DocumentRecord("synthetic", "email", "invoice.eml",
                "Invoice", """
                Item | Quantity | Unit price | Amount
                VPS | 1 | 40.00 | 40.00
                Tax: 0.00
                Total: 40.00
                Amount due: 40.00
                """, java.util.Map.of()));
        var wrong = new Analysis(List.of(new LineItem("VPS", new BigDecimal("2"),
                new BigDecimal("20.00"), new BigDecimal("40.00"))),
                new BigDecimal("40.00"), new BigDecimal("40.00"), List.of());
        when(analyst.analyze(anyString(), anyList(), anyList())).thenReturn(wrong);
        when(editor.review(anyList(), anyString())).thenReturn(APPROVED);
        PipelineRun run = orchestrator.run(new PipelineRun(documents));
        assertEquals(Stage.FAILED, run.getStage());
        assertEquals(Stage.REVIEW, run.getFailedStage());
        assertEquals(3, run.getReviews().size());
        assertTrue(run.getReviews().stream().noneMatch(Review::approved));
        assertNull(run.getEmailDraft());
        verify(editor, never()).review(anyList(), anyString());
        verify(notifier, never()).send(anyString());
    }

    @Test
    void exactSourceCorrectionCanProceedThroughNormalReview() {
        var documents = List.of(new DocumentRecord("synthetic", "email", "invoice.eml",
                "Invoice", """
                Item | Quantity | Unit price | Amount
                VPS | 1 | 40.0 | 40
                Tax: 0.00
                Total: 40.0
                Amount due: 40
                """, java.util.Map.of()));
        var wrong = new Analysis(ANALYSIS.lineItems(), new BigDecimal("41"),
                new BigDecimal("40"), List.of());
        when(analyst.analyze(anyString(), anyList(), anyList())).thenReturn(wrong, ANALYSIS);
        when(editor.review(anyList(), anyString())).thenReturn(APPROVED);
        PipelineRun run = orchestrator.run(new PipelineRun(documents));
        assertEquals(Stage.COMPLETED, run.getStage());
        assertEquals(2, run.getReviews().size());
        assertFalse(run.getReviews().getFirst().approved());
        verify(editor, times(1)).review(anyList(), anyString());
    }
}
