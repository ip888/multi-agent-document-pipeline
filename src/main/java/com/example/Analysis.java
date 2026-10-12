package com.example;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

public record Analysis(List<LineItem> lineItems, BigDecimal statedTotal, BigDecimal statedAmountDue,
        List<String> anomalies) {

    public String toMarkdown() {
        StringBuilder sb = new StringBuilder(
                "## Line items\n| Item | Quantity | Unit price | Amount |\n|---|---|---|---|\n");
        for (LineItem li : lineItems) {
            sb.append("| ").append(li.item()).append(" | ").append(li.quantity())
                    .append(" | ").append(li.unitPrice()).append(" | ").append(li.amount()).append(" |\n");
        }
        sb.append("\nStated total: ").append(statedTotal)
                .append("\nStated amount due: ").append(statedAmountDue)
                .append("\n\n## Anomalies\n");
        if (anomalies.isEmpty()) {
            sb.append("None found.\n");
        }
        for (int i = 0; i < anomalies.size(); i++) {
            sb.append(i + 1).append(". ").append(anomalies.get(i)).append("\n");
        }
        return sb.toString();
    }

    public Analysis withAnomalies(List<String> extra) {
        List<String> all = new ArrayList<>(anomalies == null ? List.of() : anomalies);
        all.addAll(extra);
        return new Analysis(lineItems, statedTotal, statedAmountDue, all);
    }

}
