package io.github.ip888.docpipeline.pipeline;

public enum Stage {
    INGEST, ANALYZE, REVIEW, WRITE_EMAIL, NOTIFY, COMPLETED, FAILED;

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED;
    }
}
