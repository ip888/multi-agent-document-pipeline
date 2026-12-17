package io.github.ip888.docpipeline.document;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public record DocumentRecord(
                String id,
                String sourceType,
                String sourceName,
                String title,
                String content,
                Map<String, String> metadata) {

        public static String toPromptText(List<DocumentRecord> documents) {
                return documents.stream()
                                .map(d -> "=== " + d.title() + " (" + d.sourceType() + ") ===\n" + d.content())
                                .collect(Collectors.joining("\n\n"));
        }

}
