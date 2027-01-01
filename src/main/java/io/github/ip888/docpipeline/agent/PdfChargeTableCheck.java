package io.github.ip888.docpipeline.agent;

import io.github.ip888.docpipeline.document.DocumentRecord;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Narrow source gate for USD PDF tables with Description / Qty x Unit price / Amount.
 * Matching copies must reconcile; copies are not additional charges. Other formats
 * are not claimed as source-verified. Does not approve the model's semantic review.
 */
final class PdfChargeTableCheck {
    private static final Pattern HEADER = Pattern.compile("Description\\s+Qty\\s+x\\s+Unit price\\s+Amount");
    private static final String NUMBER = "[0-9]{1,15}(?:\\.[0-9]{1,6})?";
    private static final Pattern ROW = Pattern.compile("(.+?)\\s+(" + NUMBER
            + ")\\s+([A-Za-z][A-Za-z0-9-]{0,15})\\s+x\\s+\\$(" + NUMBER + ")\\s+\\$(" + NUMBER + ")");
    private static final Pattern FOOTER = Pattern.compile("(Subtotal|Tax|Total|Amount due|Amount paid):\\s*\\$("
            + NUMBER + ")(?:\\s+USD)?");

    private PdfChargeTableCheck() {}

    private record Charge(String item, BigDecimal quantity, BigDecimal price, BigDecimal amount) {}
    private record Table(Map<Charge, Integer> rows, BigDecimal total, BigDecimal due) {}

    static List<String> check(List<DocumentRecord> documents, Analysis analysis) {
        var recognized = documents.stream().filter(d -> "PDF".equals(d.sourceType())
                && d.content() != null && d.content().lines()
                .anyMatch(l -> HEADER.matcher(l.strip()).matches())).toList();
        if (recognized.isEmpty()) return List.of();
        try {
            if (recognized.size() > 10) throw new IllegalArgumentException();
            Table expected = null;
            BigDecimal due = null;
            for (var document : recognized) {
                Table next = read(document.content());
                if (expected != null && (!expected.rows().equals(next.rows())
                        || expected.total().compareTo(next.total()) != 0))
                    return List.of("Recognized PDF charge tables disagree; source requires reconciliation");
                expected = next;
                if (next.due() != null) {
                    if (due != null && due.compareTo(next.due()) != 0)
                        return List.of("Recognized PDF amounts due disagree");
                    due = next.due();
                }
            }
            Map<Charge, Integer> actual = new HashMap<>();
            if (analysis == null || analysis.lineItems() == null || analysis.lineItems().size() > 100)
                throw new IllegalArgumentException();
            for (LineItem item : analysis.lineItems()) {
                actual.merge(charge(item.item(), item.quantity(), item.unitPrice(), item.amount()), 1, Integer::sum);
            }
            if (!expected.rows().equals(actual) || analysis.statedTotal() == null
                    || expected.total().compareTo(analysis.statedTotal()) != 0
                    || (due != null && (analysis.statedAmountDue() == null
                            || due.compareTo(analysis.statedAmountDue()) != 0))) {
                return List.of("Extracted PDF charge names, quantities, prices, amounts or total differ from the original table; count matching copies only once");
            }
            return List.of();
        } catch (IllegalArgumentException | NullPointerException ex) {
            return List.of("Recognized PDF charge table is malformed, incomplete or unsupported");
        }
    }

    private static Table read(String content) {
        if (content.length() > 200_000) throw new IllegalArgumentException();
        var lines = content.lines().map(String::strip).toList();
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (HEADER.matcher(lines.get(i)).matches()) {
                if (start != -1) throw new IllegalArgumentException();
                start = i;
            }
        }
        Map<Charge, Integer> rows = new HashMap<>();
        Map<String, BigDecimal> footer = new HashMap<>();
        BigDecimal sum = BigDecimal.ZERO;
        int count = 0;
        for (String line : lines.subList(start + 1, lines.size())) {
            if (line.isEmpty()) continue;
            var row = ROW.matcher(line);
            var field = FOOTER.matcher(line);
            if (row.matches()) {
                if (!footer.isEmpty() || ++count > 100) throw new IllegalArgumentException();
                var qty = new BigDecimal(row.group(2));
                var price = new BigDecimal(row.group(4));
                var amount = new BigDecimal(row.group(5));
                if (qty.signum() <= 0 || qty.multiply(price).setScale(2, RoundingMode.HALF_UP)
                        .compareTo(amount) != 0) throw new IllegalArgumentException();
                rows.merge(charge(row.group(1), qty, price, amount), 1, Integer::sum);
                sum = sum.add(amount);
            } else if (field.matches()) {
                if (count == 0 || footer.putIfAbsent(field.group(1), new BigDecimal(field.group(2))) != null)
                    throw new IllegalArgumentException();
            } else if (footer.containsKey("Total") && (footer.containsKey("Amount paid")
                    || footer.containsKey("Amount due")) && line.startsWith("Questions?")) {
                // Contact footer is not a charge; other unknown content remains fail-closed.
                continue;
            } else {
                throw new IllegalArgumentException();
            }
        }
        BigDecimal total = footer.get("Total");
        BigDecimal due = footer.get("Amount due");
        BigDecimal paid = footer.get("Amount paid");
        if (total == null || count == 0 || (due == null && paid == null)
                || sum.compareTo(total) != 0
                || (footer.containsKey("Tax") && footer.get("Tax").signum() != 0)
                || (footer.containsKey("Subtotal") && sum.compareTo(footer.get("Subtotal")) != 0)
                || (due != null && total.compareTo(due) != 0)
                || (paid != null && total.compareTo(paid) != 0))
            throw new IllegalArgumentException();
        return new Table(rows, total, due);
    }

    private static Charge charge(String name, BigDecimal qty, BigDecimal price, BigDecimal amount) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException();
        return new Charge(name.strip().replaceAll("\\s+", " "), qty.stripTrailingZeros(),
                price.stripTrailingZeros(), amount.stripTrailingZeros());
    }
}
