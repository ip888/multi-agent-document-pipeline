package com.example;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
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
            issues.add("Line items sum to " + sum + ", but the stated total is " + analysis.statedTotal());
        }
        if (analysis.statedAmountDue() != null) {
            if (sum.compareTo(analysis.statedAmountDue()) != 0) {
                issues.add("Line items sum to " + sum + ", but the stated amount due is " + analysis.statedAmountDue());
            }
        }

        return issues;
    }
}
