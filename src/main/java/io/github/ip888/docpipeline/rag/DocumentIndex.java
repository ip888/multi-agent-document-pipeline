package io.github.ip888.docpipeline.rag;

import io.github.ip888.docpipeline.document.DocumentRecord;

import java.util.List;

import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.ArrayList;
import java.util.HashMap;

@Service
public class DocumentIndex {

    private final VectorStore vectorStore;

    public DocumentIndex(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    public void index(List<DocumentRecord> chunks) {
        List<Document> documents = new ArrayList<>();
        for (DocumentRecord chunk : chunks) {
            Document document = Document.builder()
                    .id(chunk.id())
                    .text(chunk.content())
                    .metadata(new HashMap<String, Object>(chunk.metadata()))
                    .build();
            documents.add(document);
        }
        vectorStore.add(documents);
    }

    public List<Document> search(String query, int maxResults) {
        return vectorStore.similaritySearch(SearchRequest.builder()
                .query(query)
                .topK(maxResults)
                .build());
    }
}
