package io.github.ip888.docpipeline.pipeline;

import io.github.ip888.docpipeline.agent.Analysis;
import io.github.ip888.docpipeline.agent.Review;
import io.github.ip888.docpipeline.agent.SourceInvoiceCheck.PaidReceiptEvidence;
import io.github.ip888.docpipeline.document.DocumentRecord;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnore;

public class PipelineRun {

    private final UUID id = UUID.randomUUID();
    private final List<DocumentRecord> documents;
    private Stage stage = Stage.INGEST;
    private String summary;
    private Analysis analysis;
    private final List<Review> reviews = new ArrayList<>();
    private String emailDraft;
    private PaidReceiptEvidence paidReceiptEvidence;
    private boolean emailSent;
    private Stage failedStage;
    private String error;

    public PipelineRun(List<DocumentRecord> documents) {
        this.documents = documents;
    }

    public void fail(Stage stage, Exception e) {
        this.failedStage = stage;
        this.error = e.getClass().getSimpleName() + ": " + e.getMessage();
        this.stage = Stage.FAILED;
    }

    public List<String> lastIssues() {
        return reviews.isEmpty() ? List.of() : reviews.getLast().issues();
    }

    public int getRevisions() {
        return Math.max(0, reviews.size() - 1);
    }

    @JsonIgnore
    public List<DocumentRecord> getDocuments() {
        return documents;
    }

    public UUID getId() {
        return id;
    }

    public Stage getStage() {
        return stage;
    }

    public void setStage(Stage stage) {
        this.stage = stage;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public Analysis getAnalysis() {
        return analysis;
    }

    public void setAnalysis(Analysis analysis) {
        this.analysis = analysis;
    }

    public List<Review> getReviews() {
        return reviews;
    }

    public PaidReceiptEvidence getPaidReceiptEvidence() {
        return paidReceiptEvidence;
    }

    public void setPaidReceiptEvidence(PaidReceiptEvidence evidence) {
        this.paidReceiptEvidence = evidence;
    }

    public String getEmailDraft() {
        return emailDraft;
    }

    public void setEmailDraft(String emailDraft) {
        this.emailDraft = emailDraft;
    }

    public boolean isEmailSent() {
        return emailSent;
    }

    public void setEmailSent(boolean emailSent) {
        this.emailSent = emailSent;
    }

    public Stage getFailedStage() {
        return failedStage;
    }

    public String getError() {
        return error;
    }
}
