package io.github.ip888.docpipeline.agent;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Component;

@Component
public class ArithmeticCheck {

    public List<String> check(Analysis analysis) {
        List<String> issues = new ArrayList<>();
        if (analysis == null || analysis.lineItems() == null) {
            return issues;
        }

        BigDecimal sum = BigDecimal.ZERO;
        for (LineItem item : analysis.lineItems()) {
            if (item.amount() != null) {
                sum = sum.add(item.amount());
            } else {
                issues.add("Line item " + item.item() + " has no amount");
            }
        }

        if (analysis.statedTotal() != null && sum.compareTo(analysis.statedTotal()) != 0) {
            issues.add("Document is inconsistent: stated total " + Analysis.money(analysis.statedTotal())
                    + " does not equal the sum of line items " + Analysis.money(sum));
        }
        if (analysis.statedAmountDue() != null) {
            if (sum.compareTo(analysis.statedAmountDue()) != 0) {
                issues.add("Document is inconsistent: stated amount due " + Analysis.money(analysis.statedAmountDue())
                        + " does not equal the sum of line items " + Analysis.money(sum));
            }
        }

        Set<String> seen = new HashSet<>();
        Set<String> reported = new HashSet<>();
        for (LineItem item : analysis.lineItems()) {
            if (item.amount() == null) {
                continue;
            }
            String key = item.item() + "|" + item.amount().stripTrailingZeros().toPlainString();
            if (!seen.add(key) && reported.add(key)) {
                issues.add("Line item '" + item.item() + "' with amount " + Analysis.money(item.amount())
                        + " appears more than once");
            }
        }

        return issues;
    }
}
