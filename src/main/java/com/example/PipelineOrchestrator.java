package com.example;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class PipelineOrchestrator {

    private static final int MAX_REVISIONS = 2;
    private static final Logger log = LoggerFactory.getLogger(PipelineOrchestrator.class);

    private final IngestorAgent ingestorAgent;
    private final AnalystAgent analystAgent;
    private final EditorAgent editorAgent;
    private final ArithmeticCheck arithmeticCheck;
    private final EmailNotifier emailNotifier;

    public PipelineOrchestrator(IngestorAgent ingestorAgent, AnalystAgent analystAgent, EditorAgent editorAgent,
            ArithmeticCheck arithmeticCheck, EmailNotifier emailNotifier) {
        this.ingestorAgent = ingestorAgent;
        this.analystAgent = analystAgent;
        this.editorAgent = editorAgent;
        this.arithmeticCheck = arithmeticCheck;
        this.emailNotifier = emailNotifier;
    }

    public PipelineRun run(List<DocumentRecord> documents) {
        PipelineRun run = new PipelineRun(documents);
        while (!run.getStage().isTerminal()) {
            Stage current = run.getStage();
            try {
                run.setStage(execute(current, run));
            } catch (Exception e) {
                log.error("Pipeline run {} failed at {}", run.getId(), current, e);
                run.fail(current, e);
            }
        }
        return run;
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
                Review review = editorAgent.review(run.getDocuments(), run.getAnalysis().toMarkdown());
                run.getReviews().add(review);
                yield review.approved() || run.getRevisions() >= MAX_REVISIONS ? Stage.WRITE_EMAIL : Stage.ANALYZE;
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
