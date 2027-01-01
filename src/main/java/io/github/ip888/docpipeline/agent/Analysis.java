package io.github.ip888.docpipeline.agent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

public record Analysis(List<LineItem> lineItems, BigDecimal statedTotal, BigDecimal statedAmountDue,
        List<String> anomalies) {

    public String toMarkdown() {
        return markdown(false);
    }

    /** Exact numeric evidence for review; never round an extracted value. */
    public String toReviewMarkdown() {
        return markdown(true);
    }

    private String markdown(boolean exact) {
        StringBuilder sb = new StringBuilder(
                "## Line items\n| Item | Quantity | Unit price | Amount |\n|---|---|---|---|\n");
        for (LineItem li : lineItems) {
            sb.append("| ").append(li.item()).append(" | ").append(exact ? exactQuantity(li.quantity()) : li.quantity())
                    .append(" | ").append(exact ? exactMoney(li.unitPrice()) : li.unitPrice())
                    .append(" | ").append(exact ? exactMoney(li.amount()) : money(li.amount())).append(" |\n");
        }
        sb.append("\nStated total: ").append(exact ? exactMoney(statedTotal) : money(statedTotal))
                .append("\nStated amount due: ").append(exact ? exactMoney(statedAmountDue) : money(statedAmountDue))
                .append("\n\n## Anomalies\n");
        if (anomalies.isEmpty()) {
            sb.append("None found.\n");
        }
        for (int i = 0; i < anomalies.size(); i++) {
            sb.append(i + 1).append(". ").append(anomalies.get(i)).append("\n");
        }
        return sb.toString();
    }

    private static String exactQuantity(BigDecimal value) {
        return value == null ? "not stated" : value.stripTrailingZeros().toPlainString();
    }

    private static String exactMoney(BigDecimal value) {
        if (value == null) return "not stated";
        BigDecimal canonical = value.stripTrailingZeros();
        return canonical.setScale(Math.max(2, canonical.scale())).toPlainString();
    }

    static String money(BigDecimal amount) {
        return amount == null ? "not stated" : amount.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    public Analysis withAnomalies(List<String> extra) {
        List<String> all = new ArrayList<>(anomalies == null ? List.of() : anomalies);
        all.addAll(extra);
        return new Analysis(lineItems, statedTotal, statedAmountDue, all);
    }

}
