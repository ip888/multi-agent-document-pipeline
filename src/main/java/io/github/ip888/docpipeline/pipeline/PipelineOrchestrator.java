package io.github.ip888.docpipeline.pipeline;

import io.github.ip888.docpipeline.agent.Analysis;
import io.github.ip888.docpipeline.agent.AnalystAgent;
import io.github.ip888.docpipeline.agent.ArithmeticCheck;
import io.github.ip888.docpipeline.agent.EditorAgent;
import io.github.ip888.docpipeline.agent.IngestorAgent;
import io.github.ip888.docpipeline.agent.Review;
import io.github.ip888.docpipeline.agent.SourceInvoiceCheck;
import io.github.ip888.docpipeline.document.DocumentRecord;
import io.github.ip888.docpipeline.notify.EmailNotifier;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;

@Service
public class PipelineOrchestrator {

    private static final int MAX_REVISIONS = 2;
    private static final Logger log = LoggerFactory.getLogger(PipelineOrchestrator.class);

    private final IngestorAgent ingestorAgent;
    private final AnalystAgent analystAgent;
    private final EditorAgent editorAgent;
    private final ArithmeticCheck arithmeticCheck;
    private final EmailNotifier emailNotifier;
    private final PipelineRunRepository repository;
    private final ExecutorService executor;

    public PipelineOrchestrator(IngestorAgent ingestorAgent, AnalystAgent analystAgent, EditorAgent editorAgent,
            ArithmeticCheck arithmeticCheck, EmailNotifier emailNotifier, PipelineRunRepository repository,
            @Value("${pipeline.execution.workers:1}") int workers,
            @Value("${pipeline.execution.queue-capacity:5}") int queueCapacity) {
        if (workers < 1 || workers > 4 || queueCapacity < 1 || queueCapacity > 100) {
            throw new IllegalArgumentException("Expected 1-4 workers and 1-100 queued runs");
        }
        executor = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity), Thread.ofPlatform().name("pipeline-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
        this.ingestorAgent = ingestorAgent;
        this.analystAgent = analystAgent;
        this.editorAgent = editorAgent;
        this.arithmeticCheck = arithmeticCheck;
        this.emailNotifier = emailNotifier;
        this.repository = repository;
    }

    public PipelineRun submit(List<DocumentRecord> documents) {
        // Freeze both the document list and mutable metadata before asynchronous handoff.
        var snapshot = documents.stream()
                .map(doc -> new DocumentRecord(doc.id(), doc.sourceType(), doc.sourceName(),
                        doc.title(), doc.content(), doc.metadata() == null ? null
                                : Collections.unmodifiableMap(new LinkedHashMap<>(doc.metadata()))))
                .toList();
        PipelineRun run = new PipelineRun(snapshot);
        repository.save(run);
        try {
            executor.execute(() -> run(run));
        } catch (RejectedExecutionException e) {
            run.fail(Stage.INGEST, e);
            repository.save(run);
            throw e;
        }
        return run;
    }

    public PipelineRun run(PipelineRun run) {
        while (!run.getStage().isTerminal()) {
            Stage current = run.getStage();
            try {
                run.setStage(execute(current, run));
            } catch (Exception e) {
                log.error("Pipeline run {} failed at {}", run.getId(), current, e);
                run.fail(current, e);
            }
            repository.save(run);
        }
        return run;
    }

    @EventListener(ApplicationReadyEvent.class)
    void failInterruptedRuns() {
        int count = repository.failUnfinished("Interrupted by application restart");
        if (count > 0) {
            log.warn("Marked {} interrupted pipeline run(s) as FAILED", count);
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    // A durable worker uses the same actual agents and review rules, but never
    // calls the notifier or writes the legacy unfenced pipeline_run table.
    Stage executeDurableStage(PipelineRun run) {
        Stage stage = run.getStage();
        if (stage == Stage.WRITE_EMAIL || stage == Stage.NOTIFY) {
            if (run.getReviews().isEmpty() || !run.getReviews().getLast().approved()
                    || !SourceInvoiceCheck.check(run.getDocuments(), run.getAnalysis()).isEmpty()) {
                throw new IllegalStateException("Durable review evidence rejected");
            }
        }
        if (stage == Stage.NOTIFY) {
            if (run.getEmailDraft() == null || run.getEmailDraft().isBlank()) {
                throw new IllegalStateException("Missing durable draft");
            }
            run.setEmailSent(false);
            return Stage.COMPLETED;
        }
        return execute(stage, run);
    }

    private Stage execute(Stage stage, PipelineRun run) {
        return switch (stage) {
            case INGEST -> {
                run.setSummary(ingestorAgent.summarize(run.getDocuments()));
                yield Stage.ANALYZE;
            }
            case ANALYZE -> {
                run.setAnalysis(analyze(run.getSummary(), run.getDocuments(), run.lastIssues()));
                yield Stage.REVIEW;
            }
            case REVIEW -> {
                List<String> sourceIssues = SourceInvoiceCheck.check(run.getDocuments(), run.getAnalysis());
                Review review = sourceIssues.isEmpty()
                        ? editorAgent.review(run.getDocuments(), run.getAnalysis().toReviewMarkdown())
                        : new Review("Deterministic source comparison rejected extraction", false, sourceIssues);
                run.getReviews().add(review);
                if (review.approved()) {
                    yield Stage.WRITE_EMAIL;
                }
                if (run.getRevisions() >= MAX_REVISIONS) {
                    throw new IllegalStateException("Review rejected after maximum revisions; notification withheld");
                }
                yield Stage.ANALYZE;
            }
            case WRITE_EMAIL -> {
                run.setEmailDraft(editorAgent.writeEmail(run.getSummary(), run.getAnalysis().toMarkdown(),
                        run.getReviews().getLast()));
                yield Stage.NOTIFY;
            }
            case NOTIFY -> {
                run.setEmailSent(emailNotifier.send(run.getEmailDraft()));
                yield Stage.COMPLETED;
            }
            case COMPLETED, FAILED -> throw new IllegalStateException("Terminal stage: " + stage);
        };
    }

    private Analysis analyze(String summary, List<DocumentRecord> documents, List<String> feedback) {
        Analysis analysis = analystAgent.analyze(summary, documents, feedback);
        List<String> verified = arithmeticCheck.check(analysis).stream()
                .map(issue -> "[verified by code] " + issue)
                .toList();
        return analysis.withAnomalies(verified);
    }

}
