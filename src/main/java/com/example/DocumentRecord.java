package com.example;

import java.util.Map;

public record DocumentRecord(
        String id,
        String sourceType,
        String sourceName,
        String title,
        String content,
        Map<String, String> metadata) {
}
