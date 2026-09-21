package com.example;

import dev.langchain4j.agent.tool.Tool;

public class CalculatorTool {
    // Step 1: you will add @Tool methods here

    @Tool("Add two numbers")
    public double add(double a, double b) {
        return a + b;
    }

    @Tool("Subtract b from a")
    public double subtract(double a, double b) {
        return a - b;
    }

    @Tool("Multiply two numbers")
    public double multiply(double a, double b) {
        return a * b;
    }

    @Tool("Divide a by b")
    public double divide(double a, double b) {
        if (b == 0)
            throw new IllegalArgumentException("Cannot divide by zero");
        return a / b;
    }
}
