package com.example;


import com.example.ExcelDocumentParser;
import com.example.DocumentRecord;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

public class ExcelDocumentParserTest {

    @Test
    public void parsesRowsFromExcelFile() throws Exception {
        Path file = Path.of(
                getClass()
                        .getClassLoader()
                        .getResource("inventory.xlsx")
                        .toURI());

        ExcelDocumentParser parser = new ExcelDocumentParser();
        List<String> rows = parser.parseExcelDocument(file);

        assertEquals(2, rows.size());
        assertEquals(
                "Product: Laptop, Price: 1200, Stock: 5",
                rows.get(0));
        assertEquals(
                "Product: Monitor, Price: 300, Stock: 12",
                rows.get(1));
    }

    @Test
    public void parsesRowsToRecordsFromExcelFile() throws Exception {
        Path file = Path.of(
                getClass()
                        .getClassLoader()
                        .getResource("inventory.xlsx")
                        .toURI());

        ExcelDocumentParser parser = new ExcelDocumentParser();
        List<DocumentRecord> records = parser.parseExcelDocumentToRecords(file);

        assertEquals(2, records.size());
        for(DocumentRecord record : records) {
            System.out.println(record);
        }
    }
}