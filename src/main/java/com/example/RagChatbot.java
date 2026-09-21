package com.example;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import dev.langchain4j.model.ollama.OllamaChatModel;
import jakarta.mail.MessagingException;

public class RagChatbot {
    public static void main(String[] args) throws IOException, MessagingException {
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

        // create chat model
        var model = OllamaChatModel.builder()
                .baseUrl("http://localhost:11434")
                .modelName("llama3.2:1b")
                .build();

        Scanner scanner = new Scanner(System.in);
        while (true) {
            System.out.print("You: ");
            String query = scanner.nextLine();
            if ("exit".equalsIgnoreCase(query)) {
                break;
            }

            var matches = documentIndex.search(query, 3);
            String context = matches.stream()
                    .map(m -> m.embedded().text())
                    .collect(Collectors.joining("\n---\n"));

            String prompt = "Answer the question using only the context below.\n\nContext:\n"
                    + context + "\n\nQuestion:\n" + query;
            var response = model.chat(prompt);
            System.out.println("Bot: " + response);
        }
        scanner.close();
    }
}
