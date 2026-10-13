package com.example;

public record PipelineResult(String summary, String analysis, Review review, int revisions, String emailDraft,
        boolean emailSent) {
}
