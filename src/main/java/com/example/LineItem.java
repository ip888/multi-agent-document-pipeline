package com.example;

import java.math.BigDecimal;

public record LineItem(String item, BigDecimal quantity, BigDecimal unitPrice, BigDecimal amount) {
}
