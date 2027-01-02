package io.github.ip888.docpipeline.agent;

import io.github.ip888.docpipeline.document.DocumentRecord;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

/**
 * Exact extraction comparison for one explicitly formatted, zero-tax pipe-delimited invoice.
 * Other document formats retain the existing review path, not a source-verification claim.
 * Only exact positive-quantity, nonnegative-price line arithmetic is supported.
 * No inference, external calls, or correction of the model output.
 */
public final class SourceInvoiceCheck {
    private static final String HEADER = "Item | Quantity | Unit price | Amount";

    private SourceInvoiceCheck() {}

    public static List<String> check(List<DocumentRecord> documents, Analysis analysis) {
        var matching = documents.stream().filter(d -> d.content() != null &&
                d.content().lines().anyMatch(l -> l.strip().equals(HEADER))).toList();
        if (matching.isEmpty()) return PdfChargeTableCheck.check(documents, analysis);
        if (matching.size() != 1 || documents.size() != 1)
            return List.of("Source invoice table is ambiguous across documents");
        try {
            var rows = matching.getFirst().content().lines().map(String::strip).toList();
            int start = rows.indexOf(HEADER);
            if (rows.lastIndexOf(HEADER) != start)
                return List.of("Source invoice has multiple tables");
            List<LineItem> expected = new ArrayList<>();
            BigDecimal total = null, due = null;
            int footer = 0;
            BigDecimal sum = BigDecimal.ZERO;
            for (String row : rows.subList(start + 1, rows.size())) {
                if (row.isEmpty()) continue;
                if (row.startsWith("Tax:")) {
                    if (footer != 0 || expected.isEmpty()
                            || decimal(row.substring(4).strip()).signum() != 0)
                        throw new IllegalArgumentException();
                    footer = 1;
                } else if (row.startsWith("Total:")) {
                    if (footer != 1) throw new IllegalArgumentException();
                    total = decimal(row.substring(6).strip());
                    footer = 2;
                } else if (row.startsWith("Amount due:")) {
                    if (footer != 2) throw new IllegalArgumentException();
                    due = decimal(row.substring(11).strip());
                    footer = 3;
                } else if (row.contains("|")) {
                    if (footer != 0 || expected.size() >= 100) throw new IllegalArgumentException();
                    String[] parts = row.split("\\|", -1);
                    if (parts.length != 4 || parts[0].isBlank()) throw new IllegalArgumentException();
                    BigDecimal qty = decimal(parts[1].strip());
                    BigDecimal price = decimal(parts[2].strip());
                    BigDecimal amount = decimal(parts[3].strip());
                    if (qty.signum() <= 0 || price.signum() < 0 || amount.signum() < 0
                            || qty.multiply(price).compareTo(amount) != 0)
                        return List.of("Source invoice line arithmetic is inconsistent or unsupported");
                    sum = sum.add(amount);
                    expected.add(new LineItem(parts[0].strip(), qty, price, amount));
                } else {
                    // A recognized table must not silently ignore an extra footer or row.
                    throw new IllegalArgumentException();
                }
            }
            if (footer != 3 || total == null || due == null || expected.isEmpty())
                return List.of("Source invoice table is incomplete");
            if (!equal(sum, total) || !equal(sum, due))
                return List.of("Source invoice totals do not reconcile");
            if (analysis == null || analysis.lineItems() == null ||
                    !counts(expected).equals(counts(analysis.lineItems())) ||
                    !equal(total, analysis.statedTotal()) || !equal(due, analysis.statedAmountDue()))
                return List.of("Extracted line items, quantities, prices or stated totals differ from the original invoice table; re-read the exact source values");
            return List.of();
        } catch (IllegalArgumentException | NullPointerException ex) {
            return List.of("Malformed source invoice table or incomplete extracted fields");
        }
    }

    /** Document claims, not authenticated bank or accounting-ledger evidence. */
    public record PaidReceiptEvidence(String invoiceId, String receiptId, String currency,
            BigDecimal sourceStatedAmountPaid, BigDecimal historicalInvoiceAmountDue,
            String currentPayableStatus, boolean paymentActionAllowed) {}

    public static java.util.Optional<PaidReceiptEvidence> paidReceiptEvidence(
            List<DocumentRecord> documents, Analysis analysis) {
        if (!check(documents, analysis).isEmpty()) return java.util.Optional.empty();
        return PdfChargeTableCheck.paidReceiptEvidence(documents, analysis);
    }

    public static java.util.Optional<String> paidReceiptDraft(List<DocumentRecord> documents, Analysis analysis) {
        return paidReceiptEvidence(documents, analysis).map(e -> renderPaidReceiptDraft(e, analysis));
    }

    public static String renderPaidReceiptDraft(PaidReceiptEvidence paid, Analysis analysis) {
        String historical = paid.historicalInvoiceAmountDue() == null ? ""
                : "Original invoice amount due (historical): USD "
                    + paid.historicalInvoiceAmountDue().toPlainString() + "\n";
        String draft = "Subject: Receipt payment evidence for invoice " + paid.invoiceId() + "\n\n"
                + "Receipt " + paid.receiptId() + " states amount paid: USD "
                + paid.sourceStatedAmountPaid().toPlainString() + ".\n"
                + historical
                + "The verified receipt records full payment of the source charges. "
                + "Current ledger balance has not been verified. Do not initiate another payment "
                + "based on these documents; reconcile against the accounting ledger.\n";
        if (analysis.anomalies() != null && !analysis.anomalies().isEmpty())
            draft += "Additional analysis anomalies require finance review.\n";
        return draft;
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
