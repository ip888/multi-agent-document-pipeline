package io.github.ip888.docpipeline.document;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Component;

@Component
public class ExcelDocumentParser {
    public List<String> parseExcelDocument(Path filePath) throws IOException {
        try (InputStream input = Files.newInputStream(filePath);
                Workbook workbook = new XSSFWorkbook(input)) {

            DataFormatter formatter = new DataFormatter();
            Sheet sheet = workbook.getSheetAt(0);

            Row header = sheet.getRow(0);
            List<String> headers = new ArrayList<>();

            for (Cell cell : header) {
                headers.add(formatter.formatCellValue(cell));
            }

            List<String> rows = new ArrayList<>();

            for (int rowIndex = 1; rowIndex <= sheet.getLastRowNum(); rowIndex++) {
                Row row = sheet.getRow(rowIndex);

                if (row == null) {
                    continue;
                }

                StringBuilder record = new StringBuilder();

                for (int columnIndex = 0; columnIndex < headers.size(); columnIndex++) {
                    Cell cell = row.getCell(
                            columnIndex,
                            Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);

                    String value = cell == null
                            ? ""
                            : formatter.formatCellValue(cell);

                    if (!value.isBlank()) {
                        if (record.length() > 0) {
                            record.append(", ");
                        }

                        record.append(headers.get(columnIndex))
                                .append(": ")
                                .append(value);
                    }
                }

                if (record.length() > 0) {
                    rows.add(record.toString());
                }
            }

            return rows;
        }
    }

    public List<DocumentRecord> parseExcelDocumentToRecords(Path filePath) throws IOException {
        try (InputStream input = Files.newInputStream(filePath);
                Workbook workbook = new XSSFWorkbook(input)) {

            return parseWorkbookToRecords(workbook, filePath.getFileName().toString());
        }
    }

    public List<DocumentRecord> parseExcelDocumentToRecords(
            InputStream input,
            String sourceName) throws IOException {
        try (Workbook workbook = new XSSFWorkbook(input)) {
            return parseWorkbookToRecords(workbook, sourceName);
        }
    }

    private List<DocumentRecord> parseWorkbookToRecords(
            Workbook workbook,
            String sourceName) {

        DataFormatter formatter = new DataFormatter();
        Sheet sheet = workbook.getSheetAt(0);

        Row header = sheet.getRow(0);
        List<String> headers = new ArrayList<>();

        for (Cell cell : header) {
            headers.add(formatter.formatCellValue(cell));
        }

        List<DocumentRecord> records = new ArrayList<>();

        for (int rowIndex = 1; rowIndex <= sheet.getLastRowNum(); rowIndex++) {
            Row row = sheet.getRow(rowIndex);

            if (row == null) {
                continue;
            }

            Map<String, String> cellValues = new LinkedHashMap<>();

            for (int columnIndex = 0; columnIndex < headers.size(); columnIndex++) {
                Cell cell = row.getCell(
                        columnIndex,
                        Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);

                String value = cell == null
                        ? ""
                        : formatter.formatCellValue(cell);

                if (!value.isBlank()) {
                    cellValues.put(headers.get(columnIndex), value);
                }
            }

            if (!cellValues.isEmpty()) {
                records.add(ExcelRowMapper.fromRow(sourceName, rowIndex, cellValues));
            }
        }

        return records;
    }
}
