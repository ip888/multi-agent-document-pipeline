package io.github.ip888.docpipeline.rag;

import io.github.ip888.docpipeline.DocumentPipelineApplication;
import io.github.ip888.docpipeline.document.DocumentRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Integration test against the real local pgvector and Ollama (nomic-embed-text).
 * Requires: brew services start postgresql@17, ollama running.
 */
@SpringBootTest(classes = DocumentPipelineApplication.class)
public class DocumentIndexIT {

    @Autowired
    DocumentIndex documentIndex;

    @Autowired
    VectorStore vectorStore;

    private final String catId = UUID.randomUUID().toString();
    private final String invoiceId = UUID.randomUUID().toString();

    @AfterEach
    void cleanUp() {
        vectorStore.delete(List.of(catId, invoiceId));
    }

    @Test
    void indexesChunksAndFindsMostRelevantOneWithMetadata() {
        documentIndex.index(List.of(
                new DocumentRecord(catId, "TEXT", "cats.txt", "Cats",
                        "Cats are small domestic animals that purr and chase mice.",
                        Map.of("topic", "animals")),
                new DocumentRecord(invoiceId, "TEXT", "invoice.txt", "Invoice",
                        "Invoice total amount due is 250 EUR, payable by bank transfer.",
                        Map.of("topic", "billing"))));

        List<Document> results = documentIndex.search("how much do I have to pay?", 2);

        assertTrue(results.size() >= 1);
        Document top = results.get(0);
        assertEquals(invoiceId, top.getId());
        assertEquals("billing", top.getMetadata().get("topic"));
        assertTrue(top.getText().contains("250 EUR"));
    }
}
