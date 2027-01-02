package io.github.ip888.docpipeline.agent;

import io.github.ip888.docpipeline.document.DocumentRecord;
import io.github.ip888.docpipeline.document.EmailDocumentParser;
import io.github.ip888.docpipeline.document.ExcelDocumentParser;
import io.github.ip888.docpipeline.document.PdfDocumentParser;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PdfChargeTableCheckTest {
    private static BigDecimal d(String s) { return new BigDecimal(s); }
    private static LineItem line(String name, String q, String p, String a) {
        return new LineItem(name, d(q), d(p), d(a));
    }

    private static final List<LineItem> LINES = List.of(
            line("Shared CPU VM shared-1x-256mb", "720", "0.002670", "1.92"),
            line("Dedicated IPv4 address", "1", "2.00", "2"),
            line("Volume storage", "40", "0.15", "6.00"),
            line("Outbound data transfer (North America)", "120", "0.02", "2.40"),
            line("Performance VM performance-2x", "100000", "0.000111", "11.10"));
    private static Analysis analysis(List<LineItem> rows) {
        return new Analysis(rows, d("23.42"), d("23.420"), List.of());
    }

    private List<DocumentRecord> realFixture() throws Exception {
        try (var in = getClass().getClassLoader().getResourceAsStream("contoso-cloud-receipt.eml")) {
            assertNotNull(in);
            var records = new EmailDocumentParser(new ExcelDocumentParser(), new PdfDocumentParser())
                    .parseEmailDocument(in, "receipt.eml");
            assertEquals(3, records.size());
            assertEquals(2, records.stream().filter(r -> r.sourceType().equals("PDF")).count());
            // Verify the actual extracted PDFs hit the supported grammar, not a bypass.
            assertTrue(records.stream().filter(r -> r.sourceType().equals("PDF"))
                    .allMatch(r -> r.content().lines().anyMatch(l ->
                            l.strip().matches("Description\\s+Qty\\s+x\\s+Unit price\\s+Amount"))));
            return records;
        }
    }

    @Test void actualPdfCopiesReconcileWithoutDuplicatingCharges() throws Exception {
        var records = realFixture();
        assertTrue(SourceInvoiceCheck.check(records, analysis(LINES)).isEmpty());
        var doubled = new ArrayList<>(LINES);
        doubled.addAll(LINES);
        assertFalse(SourceInvoiceCheck.check(records, analysis(doubled)).isEmpty());
    }

    @Test void equalAmountWithWrongQuantityAndUnitPriceIsRejected() throws Exception {
        var rows = new ArrayList<>(LINES);
        rows.set(1, line("Dedicated IPv4 address", "2", "1", "2"));
        assertFalse(SourceInvoiceCheck.check(realFixture(), analysis(rows)).isEmpty());
    }

    @Test void missingRowsAndChangedSourceCopyCannotPass() throws Exception {
        var records = new ArrayList<>(realFixture());
        assertFalse(SourceInvoiceCheck.check(records, analysis(LINES.subList(0, 4))).isEmpty());
        for (int i = 0; i < records.size(); i++) {
            var r = records.get(i);
            if ("PDF".equals(r.sourceType())) {
                records.set(i, new DocumentRecord(r.id(), r.sourceType(), r.sourceName(), r.title(),
                        r.content().replace("Dedicated IPv4 address", "Different charge"), r.metadata()));
                break;
            }
        }
        assertFalse(SourceInvoiceCheck.check(records, analysis(LINES)).isEmpty());
    }

    @Test void equalChargesWithDifferentInvoiceIdentityOrUnitDoNotEstablishCopies() throws Exception {
        for (var replacement : List.of(
                Map.entry("Invoice number: CC8F3K2Q-0008", "Invoice number: DIFFERENT-0009"),
                Map.entry("720 hrs x", "720 days x"))) {
            var records = new ArrayList<>(realFixture());
            for (int i = 0; i < records.size(); i++) {
                var record = records.get(i);
                if ("PDF".equals(record.sourceType()) && record.content().contains("Receipt #4100-2291")) {
                    String changed = record.content().replace(replacement.getKey(), replacement.getValue());
                    assertNotEquals(record.content(), changed);
                    records.set(i, new DocumentRecord(record.id(), record.sourceType(), record.sourceName(),
                            record.title(), changed, record.metadata()));
                    break;
                }
            }
            assertFalse(SourceInvoiceCheck.check(records, analysis(LINES)).isEmpty());
        }
    }

    @Test void anotherUnrecognizedPdfCannotBeSilentlyDropped() throws Exception {
        var records = new ArrayList<>(realFixture());
        records.add(new DocumentRecord("another", "PDF", "another.pdf", "another",
                "Invoice OTHER-0001\nAdditional charges\nTotal: $23.42", Map.of()));
        assertFalse(SourceInvoiceCheck.check(records, analysis(LINES)).isEmpty());
    }

    @Test void anotherInvoiceWithIdenticalChargesCannotBeDeduplicated() throws Exception {
        var records = new ArrayList<>(realFixture());
        var invoice = records.stream().filter(r -> "PDF".equals(r.sourceType())
                && r.content().contains("Invoice CC8F3K2Q-0008")).findFirst().orElseThrow();
        records.add(new DocumentRecord("another", "PDF", "other.pdf", "other",
                invoice.content().replace("CC8F3K2Q-0008", "OTHER-0001"), Map.of()));
        assertFalse(SourceInvoiceCheck.check(records, analysis(LINES)).isEmpty());
    }

    @Test void unrecognizedOrEmptyPdfRequiresVerificationEvenWhenModelTotalsMatch() {
        for (String source : List.of("", "Invoice OTHER-0001\nTotal: $23.42",
                "Description Qty Unit Price Amount\nService 1 mo $23.42")) {
            var pdf = new DocumentRecord("unknown", "PDF", "unknown.pdf", "Unknown",
                    source, Map.of());
            var issues = SourceInvoiceCheck.check(List.of(pdf), analysis(LINES));
            assertFalse(issues.isEmpty());
            assertTrue(issues.getFirst().contains("unsupported"));
        }
    }

    @Test void paidReceiptAloneCannotInventAnAmountDue() throws Exception {
        var receipt = realFixture().stream().filter(r -> "PDF".equals(r.sourceType())
                && r.content().contains("Receipt #4100-2291")).findFirst().orElseThrow();
        assertTrue(SourceInvoiceCheck.check(List.of(receipt),
                new Analysis(LINES, d("23.42"), null, List.of())).isEmpty());
        assertFalse(SourceInvoiceCheck.check(List.of(receipt), analysis(LINES)).isEmpty());
        assertFalse(SourceInvoiceCheck.check(List.of(receipt),
                new Analysis(LINES, d("23.42"), d("0"), List.of())).isEmpty());
    }

    @Test void invoiceAndReceiptCannotSubstitutePaymentForAmountDue() throws Exception {
        for (var role : List.of("Invoice CC8F3K2Q-0008", "Receipt #4100-2291")) {
            var record = realFixture().stream().filter(r -> "PDF".equals(r.sourceType())
                    && r.content().contains(role)).findFirst().orElseThrow();
            var changed = record.content().replace(
                    role.startsWith("Invoice") ? "Amount due:" : "Amount paid:",
                    role.startsWith("Invoice") ? "Amount paid:" : "Amount due:");
            assertNotEquals(record.content(), changed);
            var altered = new DocumentRecord(record.id(), record.sourceType(), record.sourceName(),
                    record.title(), changed, record.metadata());
            assertFalse(SourceInvoiceCheck.check(List.of(altered), analysis(LINES)).isEmpty());
        }
    }

    @Test void matchedPaidReceiptDraftSeparatesHistoricalDueFromLedgerBalance() throws Exception {
        var records = realFixture();
        var draft = SourceInvoiceCheck.paidReceiptDraft(records, analysis(LINES)).orElseThrow();
        assertTrue(draft.contains("Receipt 4100-2291 states amount paid: USD 23.42"));
        assertTrue(draft.contains("Original invoice amount due (historical): USD 23.42"));
        assertTrue(draft.contains("Current ledger balance has not been verified"));
        assertTrue(draft.contains("Do not initiate another payment"));
        var invoice = records.stream().filter(r -> "PDF".equals(r.sourceType())
                && r.content().contains("Invoice CC8F3K2Q-0008")).findFirst().orElseThrow();
        assertTrue(SourceInvoiceCheck.paidReceiptDraft(List.of(invoice), analysis(LINES)).isEmpty());
        var receipt = records.stream().filter(r -> "PDF".equals(r.sourceType())
                && r.content().contains("Receipt #4100-2291")).findFirst().orElseThrow();
        var receiptOnly = SourceInvoiceCheck.paidReceiptDraft(List.of(receipt),
                new Analysis(LINES, d("23.42"), null, List.of())).orElseThrow();
        assertFalse(receiptOnly.contains("Original invoice amount due"));
        assertTrue(SourceInvoiceCheck.paidReceiptDraft(records, analysis(LINES.subList(0, 4))).isEmpty());
    }

    @Test void paidReceiptEvidenceIsTypedAndDoesNotAssertCurrentPayable() throws Exception {
        var records = realFixture();
        var evidence = SourceInvoiceCheck.paidReceiptEvidence(records, analysis(LINES)).orElseThrow();
        assertEquals("CC8F3K2Q-0008", evidence.invoiceId());
        assertEquals("4100-2291", evidence.receiptId());
        assertEquals("USD", evidence.currency());
        assertEquals(0, d("23.42").compareTo(evidence.sourceStatedAmountPaid()));
        assertEquals(0, d("23.42").compareTo(evidence.historicalInvoiceAmountDue()));
        assertEquals("UNVERIFIED", evidence.currentPayableStatus());
        assertFalse(evidence.paymentActionAllowed());
        assertTrue(SourceInvoiceCheck.paidReceiptEvidence(records, analysis(LINES.subList(0, 4))).isEmpty());
        var receipt = records.stream().filter(r -> "PDF".equals(r.sourceType())
                && r.content().contains("Receipt #4100-2291")).findFirst().orElseThrow();
        var only = SourceInvoiceCheck.paidReceiptEvidence(List.of(receipt),
                new Analysis(LINES, d("23.42"), null, List.of())).orElseThrow();
        assertNull(only.historicalInvoiceAmountDue());
        assertFalse(only.paymentActionAllowed());
    }

    @Test void recognizedIncompleteTableFailsClosed() {
        var r = new DocumentRecord("test", "PDF", "input.pdf", "test",
                "Description Qty x Unit price Amount\nService 1 mo x $2.00 $2.00\n", Map.of());
        assertFalse(SourceInvoiceCheck.check(List.of(r), analysis(LINES)).isEmpty());
    }
}
