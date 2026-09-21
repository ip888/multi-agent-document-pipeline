package com.example;

import java.util.stream.Collectors;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.P;

public class DocumentSearchTool {
    private final DocumentIndex documentIndex;

    public DocumentSearchTool(DocumentIndex documentIndex) {
        this.documentIndex = documentIndex;
    }

    @Tool("Search indexed documents and return the most relevant text chunks for a query")
    public String search(@P("the search query") String query) {
        return documentIndex.search(query, 3).stream()
                .map(match -> match.embedded().text())
                .collect(Collectors.joining("\n---\n"));
    }

}
