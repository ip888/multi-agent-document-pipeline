package io.github.ip888.docpipeline.document;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

@Component
public class TextChunker {
    public List<DocumentRecord> chunkDocument(DocumentRecord record, int chunkSize, int overlap) {
        if (chunkSize <= 0 || overlap < 0 || overlap >= chunkSize) {
            throw new IllegalArgumentException("chunkSize must be positive and overlap must be smaller than chunkSize");
        }
        String text = record.content();
        List<DocumentRecord> chunks = new ArrayList<>();
        int start = 0;
        int end = Math.min(chunkSize, text.length());
        int chunkIndex = 0;
        while (start < text.length()) {
            end = Math.min(start + chunkSize, text.length());
            String chunk = text.substring(start, end);
            Map<String, String> chunkMetadata = new HashMap<>(record.metadata());
            chunkMetadata.put("sourceId", record.id());
            chunkMetadata.put("chunkIndex", String.valueOf(chunkIndex));
            chunks.add(new DocumentRecord(
                    UUID.nameUUIDFromBytes((record.sourceName() + "|" + record.title() + "|" + chunkIndex)
                            .getBytes(StandardCharsets.UTF_8)).toString(),
                    record.sourceType(),
                    record.sourceName(),
                    record.title(),
                    chunk,
                    chunkMetadata));
            chunkIndex++;
            if (end == text.length()) {
                break;
            }
            start = end - overlap;
        }
        return chunks;
    }
}
