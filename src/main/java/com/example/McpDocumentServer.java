package com.example;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import dev.langchain4j.community.mcp.server.McpServer;
import dev.langchain4j.community.mcp.server.transport.StdioMcpServerTransport;
import jakarta.mail.MessagingException;

public class McpDocumentServer {
    public static void main(String[] args) throws IOException, MessagingException, InterruptedException {
        Path directory = args.length > 0 ? Path.of(args[0]) : Path.of("src/test/resources");

        EmailDocumentParser emailParser = new EmailDocumentParser(new ExcelDocumentParser(), new PdfDocumentParser());
        TextChunker chunker = new TextChunker();
        DocumentIndex documentIndex = new DocumentIndex();

        List<DocumentRecord> allChunks = new ArrayList<>();
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".eml")).toList()) {
                try (var inputStream = Files.newInputStream(file)) {
                    List<DocumentRecord> records = emailParser.parseEmailDocument(inputStream,
                            file.toAbsolutePath().toString());
                    for (DocumentRecord record : records) {
                        allChunks.addAll(chunker.chunkDocument(record, 500, 50));
                    }
                }
            }
            documentIndex.index(allChunks);
        }

        DocumentSearchTool tool = new DocumentSearchTool(documentIndex);
        McpServer server = new McpServer(List.of(tool));
        StdioMcpServerTransport transport = new StdioMcpServerTransport(server);
        transport.awaitClose();
    }
}
