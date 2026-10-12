package com.example;

import java.util.List;

public record Review(String verification, boolean approved, List<String> issues) {
}
