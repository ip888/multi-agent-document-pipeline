package io.github.ip888.docpipeline.rag;

import io.github.ip888.docpipeline.document.DocumentRecord;
import io.github.ip888.docpipeline.document.EmailDocumentParser;
import io.github.ip888.docpipeline.document.PdfDocumentParser;
import io.github.ip888.docpipeline.document.TextChunker;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Service;

@Service
public class IngestionService {

    private final EmailDocumentParser emailDocumentParser;
    private final PdfDocumentParser pdfDocumentParser;
    private final TextChunker textChunker;
    private final DocumentIndex documentIndex;

    public IngestionService(EmailDocumentParser emailDocumentParser,
            PdfDocumentParser pdfDocumentParser,
            TextChunker textChunker,
            DocumentIndex documentIndex) {
        this.emailDocumentParser = emailDocumentParser;
        this.pdfDocumentParser = pdfDocumentParser;
        this.textChunker = textChunker;
        this.documentIndex = documentIndex;
    }

    public List<DocumentRecord> parse(InputStream input, String fileName) throws Exception {
        List<DocumentRecord> records;
        if (fileName.toLowerCase().endsWith(".eml")) {
            records = emailDocumentParser.parseEmailDocument(input, fileName);
        } else if (fileName.toLowerCase().endsWith(".pdf")) {
            records = pdfDocumentParser.parsePdfDocumentToRecords(input, fileName);
        } else {
            throw new IllegalArgumentException("Unsupported file type: " + fileName);
        }

        return records;
    }

    public int ingest(InputStream input, String fileName) throws Exception {
        return ingest(parse(input, fileName));
    }

    public int ingest(List<DocumentRecord> records) {
        List<DocumentRecord> chunks = new ArrayList<>();
        for (DocumentRecord record : records) {
            chunks.addAll(textChunker.chunkDocument(record, 500, 50));
        }
        documentIndex.index(chunks);
        return chunks.size();
    }
}
