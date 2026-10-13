package com.example;

import java.util.List;

import org.springframework.stereotype.Service;

@Service
public class PipelineOrchestrator {

    private static final int MAX_REVISIONS = 2;

    private final IngestorAgent ingestorAgent;
    private final AnalystAgent analystAgent;
    private final EditorAgent editorAgent;
    private final ArithmeticCheck arithmeticCheck;
    private final EmailNotifier emailNotifier;

    // constructor with the three agents, as in PipelineController
    public PipelineOrchestrator(IngestorAgent ingestorAgent, AnalystAgent analystAgent, EditorAgent editorAgent,
            ArithmeticCheck arithmeticCheck, EmailNotifier emailNotifier) {
        this.ingestorAgent = ingestorAgent;
        this.analystAgent = analystAgent;
        this.editorAgent = editorAgent;
        this.arithmeticCheck = arithmeticCheck;
        this.emailNotifier = emailNotifier;
    }

    public PipelineResult run(List<DocumentRecord> documents) {
        String summary = ingestorAgent.summarize(documents);
        Analysis analysis = analyze(summary, documents, List.of());
        Review review = editorAgent.review(documents, analysis.toMarkdown());

        int revisions = 0;
        while (!review.approved() && revisions < MAX_REVISIONS) {
            analysis = analyze(summary, documents, review.issues());
            review = editorAgent.review(documents, analysis.toMarkdown());
            revisions++;
        }

        String emailDraft = editorAgent.writeEmail(summary, analysis.toMarkdown(), review);
        boolean emailSent = emailNotifier.send(emailDraft);
        return new PipelineResult(summary, analysis.toMarkdown(), review, revisions, emailDraft, emailSent);
    }

    private Analysis analyze(String summary, List<DocumentRecord> documents, List<String> feedback) {
        Analysis analysis = analystAgent.analyze(summary, documents, feedback);
        List<String> verified = arithmeticCheck.check(analysis).stream()
                .map(issue -> "[verified by code] " + issue)
                .toList();
        return analysis.withAnomalies(verified);
    }

}
