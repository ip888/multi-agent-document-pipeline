package io.github.ip888.docpipeline.document;

import java.util.Map;
import java.util.UUID;

public class ExcelRowMapper {

    public static DocumentRecord fromRow(
            String sourceName,
            int rowIndex,
            Map<String, String> cellValues) {
        StringBuilder builder = new StringBuilder();

        for (Map.Entry<String, String> entry : cellValues.entrySet()) {
            builder.append(entry.getKey()).append(": ").append(entry.getValue()).append("\n");
        }

        return new DocumentRecord(
                UUID.randomUUID().toString(),
                "EXCEL",
                sourceName,
                "Row " + rowIndex,
                builder.toString().trim(),
                cellValues);
    }
}
