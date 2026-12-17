package io.github.ip888.docpipeline.mcp;

import io.github.ip888.docpipeline.rag.DocumentIndex;

import java.util.stream.Collectors;

import org.springframework.ai.document.Document;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

@Component
public class DocumentSearchTool {

    private final DocumentIndex documentIndex;

    public DocumentSearchTool(DocumentIndex documentIndex) {
        this.documentIndex = documentIndex;
    }

    @McpTool(name = "search_documents", description = "Search the user's indexed documents (emails, PDFs, attachments) "
            + "and return the most relevant text chunks for a natural-language query", annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String searchDocuments(
            @McpToolParam(description = "Natural-language search query", required = true) String query) {
        return documentIndex.search(query, 4).stream()
                .map(Document::getText)
                .collect(Collectors.joining("\n---\n"));
    }
}
