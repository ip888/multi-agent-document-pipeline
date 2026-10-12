package com.example;

import java.util.List;

import org.springframework.stereotype.Service;

@Service
public class PipelineOrchestrator {

    private static final int MAX_REVISIONS = 2;

    private final IngestorAgent ingestorAgent;
    private final AnalystAgent analystAgent;
    private final EditorAgent editorAgent;

    // constructor with the three agents, as in PipelineController
    public PipelineOrchestrator(IngestorAgent ingestorAgent, AnalystAgent analystAgent, EditorAgent editorAgent) {
        this.ingestorAgent = ingestorAgent;
        this.analystAgent = analystAgent;
        this.editorAgent = editorAgent;
    }

    public PipelineResult run(List<DocumentRecord> documents) {
        String summary = ingestorAgent.summarize(documents);
        String analysis = analystAgent.analyze(summary, documents, List.of());
        Review review = editorAgent.review(documents, analysis);

        int revisions = 0;
        while (!review.approved() && revisions < MAX_REVISIONS) {
            analysis = analystAgent.analyze(summary, documents, review.issues());
            review = editorAgent.review(documents, analysis);
            revisions++;
        }

        String emailDraft = editorAgent.writeEmail(summary, analysis, review);
        return new PipelineResult(summary, analysis, review, revisions, emailDraft);
    }
}
