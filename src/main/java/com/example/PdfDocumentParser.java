package com.example;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

@Component
public class PdfDocumentParser {
    public List<DocumentRecord> parsePdfDocumentToRecords(InputStream input, String sourceName) throws IOException {
        byte[] bytes = input.readAllBytes();
        // Implement PDF parsing logic here using the bytes array
        try (PDDocument document = Loader.loadPDF(bytes)) {
            // Implement PDF parsing logic using the document object
            String text = new PDFTextStripper().getText(document);
            return List.of(
                    new DocumentRecord(UUID.randomUUID().toString(), "PDF", sourceName, sourceName, text, Map.of())); // Return
        }
    }
}
