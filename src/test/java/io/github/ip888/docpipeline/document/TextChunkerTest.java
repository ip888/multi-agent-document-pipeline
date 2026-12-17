package io.github.ip888.docpipeline.document;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

public class TextChunkerTest {

    @Test
    public void splitsTextIntoOverlappingChunksWithMetadata() {
        String text = "a".repeat(1000);
        DocumentRecord record = new DocumentRecord(
                UUID.randomUUID().toString(), "EMAIL", "source.eml", "title", text, Map.of("subject", "hi"));

        List<DocumentRecord> chunks = new TextChunker().chunkDocument(record, 500, 50);

        assertEquals(3, chunks.size());
        assertEquals(500, chunks.get(0).content().length());
        assertEquals(500, chunks.get(1).content().length());
        assertEquals(100, chunks.get(2).content().length());
        assertEquals("0", chunks.get(0).metadata().get("chunkIndex"));
        assertEquals("1", chunks.get(1).metadata().get("chunkIndex"));
        assertEquals("2", chunks.get(2).metadata().get("chunkIndex"));
        assertEquals(record.id(), chunks.get(0).metadata().get("sourceId"));
        assertEquals("hi", chunks.get(0).metadata().get("subject"));
        assertTrue(!chunks.get(0).id().equals(chunks.get(1).id()));
    }

    @Test
    public void terminatesWhenTextShorterThanChunkSize() {
        DocumentRecord record = new DocumentRecord(
                UUID.randomUUID().toString(), "EMAIL", "source.eml", "title", "short text", Map.of());

        List<DocumentRecord> chunks = new TextChunker().chunkDocument(record, 500, 50);

        assertEquals(1, chunks.size());
        assertEquals("short text", chunks.get(0).content());
    }

    @Test
    public void rejectsOverlapGreaterThanOrEqualToChunkSize() {
        DocumentRecord record = new DocumentRecord(
                UUID.randomUUID().toString(), "EMAIL", "source.eml", "title", "text", Map.of());

        assertThrows(IllegalArgumentException.class,
                () -> new TextChunker().chunkDocument(record, 100, 100));
    }
}
