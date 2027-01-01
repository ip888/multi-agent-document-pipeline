package io.github.ip888.docpipeline.agent;

import io.github.ip888.docpipeline.document.DocumentRecord;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SourceInvoiceCheckTest {
    private static final String TABLE = """
            Synthetic invoice
            Currency: USD
            Item | Quantity | Unit price | Amount
            Storage | 2 | 1.25 | 2.50
            Network | 3 | 0.80 | 2.40
            Tax: 0.00
            Total: 4.90
            Amount due: 4.90
            """;

    private static final Analysis EXACT = new Analysis(List.of(
            new LineItem("Network", new BigDecimal("3"), new BigDecimal("0.8"), new BigDecimal("2.400")),
            new LineItem("Storage", new BigDecimal("2.0"), new BigDecimal("1.25"), new BigDecimal("2.5"))),
            new BigDecimal("4.9"), new BigDecimal("4.90"), List.of());

    private List<String> check(String text, Analysis a) {
        return SourceInvoiceCheck.check(List.of(new DocumentRecord(
                "test", "EMAIL", "invoice.eml", "Synthetic", text, Map.of())), a);
    }

    @Test void exactRowsMayBeReorderedAndUseEquivalentDecimals() {
        assertTrue(check(TABLE, EXACT).isEmpty());
    }

    @Test void recognizedUnsupportedTaxAndMalformedFootersFailClosed() {
        for (String text : List.of(TABLE.replace("Tax: 0.00", "Tax: 0.01"),
                TABLE.replace("Tax: 0.00\n", ""),
                TABLE + "Extra adjustment: 1.00\n",
                TABLE + "Total: 4.90\n",
                TABLE.replace("Total: 4.90\nAmount due: 4.90", "Amount due: 4.90\nTotal: 4.90"),
                TABLE.replace("2 | 1.25 | 2.50", "2 | 1.20 | 2.50"),
                TABLE.replace("Total: 4.90", "Total: 4.91"))) {
            assertFalse(check(text, EXACT).isEmpty(), text);
        }
    }

    @Test void wrongQuantityAndPriceWithSameAmountDoNotPass() {
        var a = new Analysis(List.of(EXACT.lineItems().getFirst(),
                new LineItem("Storage", BigDecimal.ONE, new BigDecimal("2.50"), new BigDecimal("2.50"))),
                EXACT.statedTotal(), EXACT.statedAmountDue(), List.of());
        assertFalse(check(TABLE, a).isEmpty());
    }

    @Test void reviewEvidenceCanonicalizesEquivalentDecimalsWithoutRounding() {
        var equivalent = new Analysis(List.of(
                new LineItem("Network", new BigDecimal("3.00"), new BigDecimal("0.80"), new BigDecimal("2.40")),
                new LineItem("Storage", new BigDecimal("2"), new BigDecimal("1.2500"), new BigDecimal("2.50"))),
                new BigDecimal("4.900"), new BigDecimal("4.9"), List.of());
        assertEquals(EXACT.toReviewMarkdown(), equivalent.toReviewMarkdown());
        assertTrue(EXACT.toReviewMarkdown().contains("| Network | 3 | 0.80 | 2.40 |"));
        var changed = new Analysis(List.of(EXACT.lineItems().getFirst(),
                new LineItem("Storage", BigDecimal.ONE, new BigDecimal("2.50"), new BigDecimal("2.50"))),
                EXACT.statedTotal(), EXACT.statedAmountDue(), List.of());
        assertNotEquals(EXACT.toReviewMarkdown(), changed.toReviewMarkdown());
        assertFalse(check(TABLE, changed).isEmpty());
        var precise = new Analysis(List.of(new LineItem("Precise", BigDecimal.ONE,
                new BigDecimal("0.801"), new BigDecimal("0.801"))),
                new BigDecimal("0.801"), new BigDecimal("0.801"), List.of());
        assertTrue(precise.toReviewMarkdown().contains("| Precise | 1 | 0.801 | 0.801 |"));
        assertTrue(precise.toReviewMarkdown().contains("Stated total: 0.801"));
    }

    @Test void otherFormatsAreNotClaimedAsSourceVerified() {
        assertTrue(check("Ordinary receipt without a supported table", EXACT).isEmpty());
    }
}
