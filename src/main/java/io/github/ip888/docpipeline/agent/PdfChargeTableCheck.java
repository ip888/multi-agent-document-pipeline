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
 * are held for verification when a PDF is present. Does not approve the model's semantic review.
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
    private record SourceCharge(Charge charge, String unit) {}
    private record Table(Map<Charge, Integer> rows, Map<SourceCharge, Integer> sourceRows,
            BigDecimal total, BigDecimal due, BigDecimal paid, String invoiceId, String receiptId) {}
    private static final Pattern INVOICE = Pattern.compile("Invoice ([A-Za-z0-9-]{1,80})");
    private static final Pattern RECEIPT = Pattern.compile("Receipt #([A-Za-z0-9-]{1,80})");
    private static final Pattern INVOICE_REFERENCE = Pattern.compile("Invoice number: ([A-Za-z0-9-]{1,80})");

    static List<String> check(List<DocumentRecord> documents, Analysis analysis) {
        var recognized = documents.stream().filter(d -> "PDF".equals(d.sourceType())
                && d.content() != null && d.content().lines()
                .anyMatch(l -> HEADER.matcher(l.strip()).matches())).toList();
        if (recognized.isEmpty()) {
            // A PDF with an unknown layout (including empty extraction) has no
            // deterministic financial evidence. Hold for verification rather than
            // allowing a model-only approval. Non-PDF legacy formats are unchanged.
            if (documents.stream().anyMatch(d -> "PDF".equals(d.sourceType())))
                return List.of("PDF source layout is unsupported; human verification required before approval");
            return List.of();
        }
        try {
            if (recognized.size() > 10) throw new IllegalArgumentException();
            if (documents.stream().anyMatch(d -> "PDF".equals(d.sourceType()) && !recognized.contains(d)))
                return List.of("Additional PDF has unsupported source layout; reconcile all documents before approval");
            Table expected = null;
            BigDecimal due = null;
            boolean invoiceSeen = false, receiptSeen = false;
            for (var document : recognized) {
                Table next = read(document.content());
                // Equal amounts alone do not establish that two documents are copies.
                if ((next.receiptId() == null && invoiceSeen) || (next.receiptId() != null && receiptSeen))
                    return List.of("Multiple invoice or receipt records require explicit transaction reconciliation");
                if (next.receiptId() == null) invoiceSeen = true; else receiptSeen = true;
                if (expected != null && (!expected.invoiceId().equals(next.invoiceId())
                        || !expected.sourceRows().equals(next.sourceRows())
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
                    || (due == null ? analysis.statedAmountDue() != null
                            : analysis.statedAmountDue() == null
                                    || due.compareTo(analysis.statedAmountDue()) != 0)) {
                return List.of("Extracted PDF charge names, quantities, prices, amounts or total differ from the original table; count matching copies only once");
            }
            return List.of();
        } catch (IllegalArgumentException | NullPointerException ex) {
            return List.of("Recognized PDF charge table is malformed, incomplete or unsupported");
        }
    }

    /**
     * A verified receipt proves the document states a payment, not the live ledger balance.
     * Retain the invoice's original due separately; never generate another payment request
     * from the historical field. Only supported, fully reconciled PDFs reach this branch.
     */
    static java.util.Optional<String> paidReceiptDraft(List<DocumentRecord> documents, Analysis analysis) {
        if (!check(documents, analysis).isEmpty()) return java.util.Optional.empty();
        var tables = documents.stream().filter(d -> "PDF".equals(d.sourceType()))
                .map(d -> read(d.content())).toList();
        var receipt = tables.stream().filter(t -> t.paid() != null).findFirst();
        if (receipt.isEmpty()) return java.util.Optional.empty();
        Table paid = receipt.get();
        var invoice = tables.stream().filter(t -> t.due() != null).findFirst();
        String historical = invoice.map(t -> "Original invoice amount due (historical): USD "
                + t.due().toPlainString() + "\n").orElse("");
        String draft = "Subject: Receipt payment evidence for invoice " + paid.invoiceId() + "\n\n"
                + "Receipt " + paid.receiptId() + " states amount paid: USD "
                + paid.paid().toPlainString() + ".\n"
                + historical
                + "The verified receipt records full payment of the source charges. "
                + "Current ledger balance has not been verified. Do not initiate another payment "
                + "based on these documents; reconcile against the accounting ledger.\n";
        if (analysis.anomalies() != null && !analysis.anomalies().isEmpty())
            draft += "Additional analysis anomalies require finance review.\n";
        return java.util.Optional.of(draft);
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
        if (start < 0) throw new IllegalArgumentException();
        String invoiceId = null, receiptId = null;
        boolean invoiceTitle = false, invoiceReference = false;
        for (String line : lines.subList(0, start)) {
            var invoice = INVOICE.matcher(line);
            var receipt = RECEIPT.matcher(line);
            var reference = INVOICE_REFERENCE.matcher(line);
            if (invoice.matches() || reference.matches()) {
                if (invoiceId != null) throw new IllegalArgumentException();
                invoiceTitle = invoice.matches();
                invoiceReference = !invoiceTitle;
                invoiceId = (invoiceTitle ? invoice : reference).group(1);
            } else if (receipt.matches()) {
                if (receiptId != null) throw new IllegalArgumentException();
                receiptId = receipt.group(1);
            }
        }
        if (invoiceId == null || (receiptId == null ? !invoiceTitle : !invoiceReference))
            throw new IllegalArgumentException();
        Map<Charge, Integer> rows = new HashMap<>();
        Map<SourceCharge, Integer> sourceRows = new HashMap<>();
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
                var charge = charge(row.group(1), qty, price, amount);
                rows.merge(charge, 1, Integer::sum);
                sourceRows.merge(new SourceCharge(charge, row.group(3)), 1, Integer::sum);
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
        if (total == null || count == 0
                || (receiptId == null ? due == null || paid != null : paid == null || due != null)
                || sum.compareTo(total) != 0
                || (footer.containsKey("Tax") && footer.get("Tax").signum() != 0)
                || (footer.containsKey("Subtotal") && sum.compareTo(footer.get("Subtotal")) != 0)
                || (due != null && total.compareTo(due) != 0)
                || (paid != null && total.compareTo(paid) != 0))
            throw new IllegalArgumentException();
        return new Table(rows, sourceRows, total, due, paid, invoiceId, receiptId);
    }

    private static Charge charge(String name, BigDecimal qty, BigDecimal price, BigDecimal amount) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException();
        return new Charge(name.strip().replaceAll("\\s+", " "), qty.stripTrailingZeros(),
                price.stripTrailingZeros(), amount.stripTrailingZeros());
    }
}
