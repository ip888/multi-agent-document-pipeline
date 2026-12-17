package io.github.ip888.docpipeline.document;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;

import org.junit.jupiter.api.Test;

public class EmailDocumentParserTest {

    @Test
    public void parsesReceiptEmailWithPdfAttachments() throws Exception {
        List<DocumentRecord> records;
        try (InputStream input = getClass().getClassLoader()
                .getResourceAsStream("contoso-cloud-receipt.eml")) {
            records = new EmailDocumentParser(new ExcelDocumentParser(), new PdfDocumentParser()).parseEmailDocument(input, "receipt.eml");
        }

        assertEquals(3, records.size());

        DocumentRecord emailRecord = records.get(0);
        assertEquals("EMAIL", emailRecord.sourceType());
        assertEquals("Your receipt from Contoso Cloud, Inc. #4100-2291", emailRecord.metadata().get("subject"));
        assertFalse(emailRecord.content().contains("<html"));

        long pdfRecords = records.stream().filter(r -> "PDF".equals(r.sourceType())).count();
        assertEquals(2, pdfRecords);
        for (DocumentRecord record : records) {
            if ("PDF".equals(record.sourceType())) {
                assertTrue(record.content().length() > 100);
            }
        }
    }
}
