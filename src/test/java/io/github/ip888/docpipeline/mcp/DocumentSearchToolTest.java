package io.github.ip888.docpipeline.mcp;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.List;
import io.github.ip888.docpipeline.rag.DocumentIndex;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

class DocumentSearchToolTest {
    @Test
    void invalidQueryNeverTouchesIndex() {
        var index = mock(DocumentIndex.class);
        var tool = new DocumentSearchTool(index);
        assertThrows(IllegalArgumentException.class, () -> tool.searchDocuments(null));
        assertThrows(IllegalArgumentException.class, () -> tool.searchDocuments("  "));
        assertThrows(IllegalArgumentException.class, () -> tool.searchDocuments("x".repeat(2049)));
        verifyNoInteractions(index);
    }

    @Test
    void trimsQueryAndBoundsReturnedChunk() {
        var index = mock(DocumentIndex.class);
        when(index.search("invoice", 4)).thenReturn(List.of(Document.builder().text("x".repeat(5000)).build()));
        var result = new DocumentSearchTool(index).searchDocuments(" invoice ");
        assertEquals(4096, result.length());
        verify(index).search("invoice", 4);
    }
}
