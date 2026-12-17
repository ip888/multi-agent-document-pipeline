package io.github.ip888.docpipeline.agent;

import java.util.List;

public record Review(String verification, boolean approved, List<String> issues) {
}
