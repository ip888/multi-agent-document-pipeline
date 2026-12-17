package io.github.ip888.docpipeline.agent;

import java.math.BigDecimal;

public record LineItem(String item, BigDecimal quantity, BigDecimal unitPrice, BigDecimal amount) {
}
