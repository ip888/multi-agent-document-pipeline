package io.github.ip888.docpipeline.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;

class ArithmeticCheckTest {

    private final ArithmeticCheck check = new ArithmeticCheck();

    private static LineItem item(String name, String amount) {
        return new LineItem(name, BigDecimal.ONE, new BigDecimal(amount), new BigDecimal(amount));
    }

    private static final List<LineItem> NORTHWIND_ITEMS = List.of(
            item("VPS", "40.00"), item("IP", "10.00"), item("Managed backups", "15.00"),
            item("Block storage", "15.00"), item("DNS", "5.00"));

    private static Analysis analysis(List<LineItem> items, String total, String due) {
        return new Analysis(items, total == null ? null : new BigDecimal(total),
                due == null ? null : new BigDecimal(due), List.of());
    }

    @Test
    void consistentInvoiceHasNoIssues() {
        assertEquals(List.of(), check.check(analysis(NORTHWIND_ITEMS, "85.00", "85.00")));
    }

    @Test
    void totalAndAmountDueMismatchAreBothReported() {
        List<String> issues = check.check(analysis(NORTHWIND_ITEMS, "112.50", "142.50"));

        assertEquals(2, issues.size(), issues.toString());
        assertTrue(issues.get(0).contains("85") && issues.get(0).contains("112.50"), issues.get(0));
        assertTrue(issues.get(1).contains("85") && issues.get(1).contains("142.50"), issues.get(1));
    }

    @Test
    void amountsAreShownWithTwoDecimals() {
        List<String> issues = check.check(analysis(List.of(item("VPS", "85.0")), "112.5", null));

        assertEquals(List.of("Document is inconsistent: stated total 112.50 does not equal the sum of line items 85.00"),
                issues);
    }

    @Test
    void differentScaleIsStillEqual() {
        assertEquals(List.of(), check.check(analysis(NORTHWIND_ITEMS, "85", "85.0")));
    }

    @Test
    void missingStatedAmountsAreNotCompared() {
        assertEquals(List.of(), check.check(analysis(NORTHWIND_ITEMS, null, null)));
    }

    @Test
    void lineItemWithoutAmountIsReported() {
        List<LineItem> items = List.of(item("VPS", "40.00"),
                new LineItem("IP", BigDecimal.ONE, null, null));

        List<String> issues = check.check(analysis(items, "40.00", null));

        assertEquals(1, issues.size(), issues.toString());
        assertTrue(issues.get(0).contains("IP"), issues.get(0));
    }

    @Test
    void issuesDoNotLeakBetweenCalls() {
        check.check(analysis(NORTHWIND_ITEMS, "112.50", "142.50"));

        assertEquals(List.of(), check.check(analysis(NORTHWIND_ITEMS, "85.00", "85.00")));
    }

    @Test
    void duplicatedLineItemIsReportedOnce() {
        List<LineItem> items = List.of(item("VPS", "40.00"), item("Managed backups", "15.00"),
                item("Managed backups", "15.0"), item("Managed backups", "15.00"));

        List<String> issues = check.check(analysis(items, "85.00", null));

        assertEquals(1, issues.size(), issues.toString());
        assertTrue(issues.get(0).contains("Managed backups"), issues.get(0));
    }

    @Test
    void sameItemWithDifferentAmountIsNotADuplicate() {
        List<LineItem> items = List.of(item("Bandwidth", "5.00"), item("Bandwidth", "7.00"));

        assertEquals(List.of(), check.check(analysis(items, "12.00", null)));
    }

    @Test
    void nullListsFromTheModelDoNotCrash() {
        assertEquals(List.of(), check.check(new Analysis(null, null, null, null)));
    }
}
