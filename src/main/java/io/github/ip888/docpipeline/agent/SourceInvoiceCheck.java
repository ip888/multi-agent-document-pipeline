package io.github.ip888.docpipeline.agent;

import io.github.ip888.docpipeline.document.DocumentRecord;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

/**
 * Exact extraction comparison for one explicitly formatted, pipe-delimited invoice.
 * Other document formats retain the existing review path, not a source-verification claim.
 * No inference, external calls, or correction of the model output.
 */
public final class SourceInvoiceCheck {
    private static final String HEADER = "Item | Quantity | Unit price | Amount";

    private SourceInvoiceCheck() {}

    public static List<String> check(List<DocumentRecord> documents, Analysis analysis) {
        var matching = documents.stream().filter(d -> d.content() != null &&
                d.content().lines().anyMatch(l -> l.strip().equals(HEADER))).toList();
        if (matching.isEmpty()) return List.of();
        if (matching.size() != 1 || documents.size() != 1)
            return List.of("Source invoice table is ambiguous across documents");
        try {
            var rows = matching.getFirst().content().lines().map(String::strip).toList();
            int start = rows.indexOf(HEADER);
            if (rows.lastIndexOf(HEADER) != start)
                return List.of("Source invoice has multiple tables");
            List<LineItem> expected = new ArrayList<>();
            BigDecimal total = null, due = null;
            boolean footer = false;
            for (String row : rows.subList(start + 1, rows.size())) {
                if (row.isEmpty()) continue;
                if (row.startsWith("Tax:")) {
                    if (footer) throw new IllegalArgumentException();
                    decimal(row.substring(4).strip());
                    footer = true;
                } else if (row.startsWith("Total:")) {
                    if (total != null) throw new IllegalArgumentException();
                    total = decimal(row.substring(6).strip());
                    footer = true;
                } else if (row.startsWith("Amount due:")) {
                    if (due != null) throw new IllegalArgumentException();
                    due = decimal(row.substring(11).strip());
                    footer = true;
                } else if (row.contains("|")) {
                    if (footer) throw new IllegalArgumentException();
                    String[] parts = row.split("\\|", -1);
                    if (parts.length != 4 || parts[0].isBlank()) throw new IllegalArgumentException();
                    expected.add(new LineItem(parts[0].strip(), decimal(parts[1].strip()),
                            decimal(parts[2].strip()), decimal(parts[3].strip())));
                } else if (!footer) {
                    throw new IllegalArgumentException();
                }
            }
            if (expected.isEmpty() || total == null || due == null)
                return List.of("Source invoice table is incomplete");
            if (analysis == null || analysis.lineItems() == null ||
                    !counts(expected).equals(counts(analysis.lineItems())) ||
                    !equal(total, analysis.statedTotal()) || !equal(due, analysis.statedAmountDue()))
                return List.of("Extracted line items, quantities, prices or stated totals differ from the original invoice table; re-read the exact source values");
            return List.of();
        } catch (IllegalArgumentException | NullPointerException ex) {
            return List.of("Malformed source invoice table or incomplete extracted fields");
        }
    }

    private static BigDecimal decimal(String text) {
        if (!text.matches("-?[0-9]{1,15}(\\.[0-9]{1,6})?")) throw new IllegalArgumentException();
        return new BigDecimal(text);
    }

    private static boolean equal(BigDecimal a, BigDecimal b) {
        return b != null && a.compareTo(b) == 0;
    }

    private record Row(String item, BigDecimal qty, BigDecimal price, BigDecimal amount) {}

    private static Map<Row, Integer> counts(List<LineItem> lines) {
        Map<Row, Integer> result = new HashMap<>();
        for (LineItem li : lines) {
            var row = new Row(li.item().strip(), li.quantity().stripTrailingZeros(),
                    li.unitPrice().stripTrailingZeros(), li.amount().stripTrailingZeros());
            result.merge(row, 1, Integer::sum);
        }
        return result;
    }
}
