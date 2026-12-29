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
            new PipelineOrchestrator(ingestor, analyst, editor, new ArithmeticCheck(), notifier, repository);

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
}
