package com.example;

import java.util.List;

import java.util.ArrayList;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaEmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

public class DocumentIndex {
    private final EmbeddingModel embeddingModel;
    private final InMemoryEmbeddingStore<TextSegment> embeddingStore;

    public DocumentIndex() {
        this.embeddingModel = OllamaEmbeddingModel.builder()
                .baseUrl("http://localhost:11434") // Replace with actual base URL
                .modelName("nomic-embed-text") // Replace with actual model name
                .build();
        this.embeddingStore = new InMemoryEmbeddingStore<>(); // Replace with actual initialization
    }

    public void index(List<DocumentRecord> chunks) {
        List<TextSegment> textSegments = new ArrayList<>();
        for (DocumentRecord chunk : chunks) {
            TextSegment textSegment = TextSegment.from(chunk.content(), Metadata.from(chunk.metadata()));
            textSegments.add(textSegment);
        }
        List<Embedding> embeddings = embeddingModel.embedAll(textSegments).content();
        embeddingStore.addAll(embeddings, textSegments);
    }

    public List<EmbeddingMatch<TextSegment>> search(String query, int maxResults) {
        Embedding queryEmbedding = embeddingModel.embed(query).content();
        EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                .queryEmbedding(queryEmbedding)
                .maxResults(maxResults)
                .build();
        return embeddingStore.search(request).matches();
    }
}
