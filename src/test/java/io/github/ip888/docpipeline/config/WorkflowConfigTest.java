package io.github.ip888.docpipeline.config;

import java.net.URI;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.ip888.docpipeline.config.WorkflowConfig.*;

class WorkflowConfigTest {
    private static final URI LOCAL = URI.create("http://127.0.0.1:11434");
    private static final Map<String, Budget> BUDGETS = Map.of(
            "llm", new Budget(2, 60, 2, 120000, 2),
            "db", new Budget(4, 600, 4, 1000, 1));
    private static final Map<String, Model> MODELS = Map.of(
            "chat", new Model(Kind.CHAT, "ollama", "qwen3.5:4b", LOCAL, null, "llm", 1024));
    private static Step step(String in, String out, Set<String> deps) {
        return new Step(in, out, deps, Set.of("chat"), Map.of("llm", 1, "db", 1), 2);
    }
    private static WorkflowConfig config(Map<String, Step> steps, Map<String, Model> models) {
        return new WorkflowConfig(1, "document.v1", Backend.LOCAL, 4, 16, BUDGETS, models, steps);
    }
    private static Map<String, Step> validSteps() {
        return Map.of("ingest", step("document.v1", "summary.v1", Set.of()),
                      "analyze", step("summary.v1", "analysis.v1", Set.of("ingest")));
    }
    private static Preflight validate(WorkflowConfig c) {
        return c.validate(new DeploymentPolicy(Map.of(LOCAL, "llm"), BUDGETS, Set.of(Backend.LOCAL)));
    }

    @Test void sharedModelBudgetIsNotMultipliedByWorkerCount() {
        var result = validate(config(validSteps(), MODELS));
        assertEquals(4L, result.upperBoundDemand().get("llm").longValue());
        assertEquals(1, result.warnings().size());
        assertTrue(result.warnings().getFirst().contains("shared capacity 2"));
    }

    @Test void unknownDependencyAndIncompatibleSchemaAreRejected() {
        for (Step invalid : List.of(
                step("summary.v1", "analysis.v1", Set.of("missing")),
                step("wrong.v1", "analysis.v1", Set.of("ingest")))) {
            var steps = new HashMap<>(validSteps());
            steps.put("analyze", invalid);
            assertThrows(IllegalArgumentException.class, () -> validate(config(steps, MODELS)));
        }
    }

    @Test void cyclesAreRejectedEvenWhenSchemasMatch() {
        var steps = Map.of("a", step("document.v1", "document.v1", Set.of("b")),
                           "b", step("document.v1", "document.v1", Set.of("a")));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> validate(config(steps, MODELS))).getMessage().contains("cycle"));
    }

    @Test void impossibleResourceCostAndMissingModelPermitAreRejected() {
        for (var permits : List.of(Map.of("llm", 3), Map.of("db", 1), Map.of("unknown", 1, "llm", 1))) {
            var s = new Step("document.v1", "summary.v1", Set.of(), Set.of("chat"), permits, 1);
            assertThrows(IllegalArgumentException.class, () -> validate(config(Map.of("a", s), MODELS)));
        }
    }

    @Test void unknownEndpointAndLiteralCredentialsAreRejectedWithoutEchoingSecret() {
        var invalid = List.of(
                new Model(Kind.CHAT, "ollama", "qwen3.5:4b", URI.create("https://example.invalid"), null, "llm", 1024),
                new Model(Kind.CHAT, "ollama", "qwen3.5:4b", LOCAL, "literal-not-a-secret-ref", "llm", 1024));
        for (var model : invalid) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> validate(config(validSteps(), Map.of("chat", model))));
            assertFalse(e.getMessage().contains("literal-not-a-secret-ref"));
        }
    }

    @Test void unavailableBackendCannotBeActivated() {
        var c = new WorkflowConfig(1, "document.v1", Backend.NANOVM, 4, 16, BUDGETS, MODELS, validSteps());
        assertThrows(IllegalArgumentException.class, () -> validate(c));
    }

    @Test void configurationCopiesCallerCollections() {
        var steps = new HashMap<>(validSteps());
        var c = config(steps, MODELS);
        steps.clear();
        assertEquals(2, c.steps().size());
        assertThrows(UnsupportedOperationException.class, () -> c.steps().clear());
        validate(c);
    }

    @Test void deploymentAliasesCannotMultiplyPhysicalPoolBudget() {
        URI alias = URI.create("http://localhost:11434");
        var policy = new DeploymentPolicy(Map.of(LOCAL, "llm", alias, "llm"),
                BUDGETS, Set.of(Backend.LOCAL));
        var models = new HashMap<>(MODELS);
        models.put("embedding", new Model(Kind.EMBEDDING, "ollama", "nomic-embed-text",
                alias, null, "llm", 1024));
        var steps = Map.of("a", new Step("document.v1", "summary.v1", Set.of(),
                Set.of("chat"), Map.of("llm", 1), 2),
                "b", new Step("document.v1", "summary.v1", Set.of(),
                Set.of("embedding"), Map.of("llm", 1), 2));
        assertEquals(4L, config(steps, models).validate(policy).upperBoundDemand().get("llm").longValue());
        models.put("embedding", new Model(Kind.EMBEDDING, "ollama", "nomic-embed-text",
                alias, null, "db", 1024));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> config(steps, models).validate(policy)).getMessage().contains("deployment-assigned"));
    }

    @Test void distinctDeploymentPoolsKeepIndependentDemand() {
        URI other = URI.create("http://127.0.0.1:11435");
        var budgets = new HashMap<>(BUDGETS);
        budgets.put("llm2", BUDGETS.get("llm"));
        var models = new HashMap<>(MODELS);
        models.put("embedding", new Model(Kind.EMBEDDING, "ollama", "nomic-embed-text",
                other, null, "llm2", 1024));
        var steps = Map.of("a", new Step("document.v1", "summary.v1", Set.of(),
                Set.of("chat"), Map.of("llm", 1), 2),
                "b", new Step("document.v1", "summary.v1", Set.of(),
                Set.of("embedding"), Map.of("llm2", 1), 2));
        var c = new WorkflowConfig(1, "document.v1", Backend.LOCAL, 4, 16, budgets, models, steps);
        var p = new DeploymentPolicy(Map.of(LOCAL, "llm", other, "llm2"), budgets, Set.of(Backend.LOCAL));
        assertEquals(Map.of("llm", 2L, "llm2", 2L), c.validate(p).upperBoundDemand());
        assertTrue(c.validate(p).warnings().isEmpty());
    }

    @Test void unauthorizedResourcesAndInflatedBudgetsFailClosed() {
        var policy = new DeploymentPolicy(Map.of(LOCAL, "llm"), BUDGETS, Set.of(Backend.LOCAL));
        for (var budgets : List.of(
                Map.of("llm", new Budget(3, 60, 2, 120000, 2), "db", BUDGETS.get("db")),
                Map.of("llm", BUDGETS.get("llm"), "db", BUDGETS.get("db"),
                        "extra", BUDGETS.get("llm")))) {
            var c = new WorkflowConfig(1, "document.v1", Backend.LOCAL, 4, 16, budgets, MODELS, validSteps());
            assertThrows(IllegalArgumentException.class, () -> c.validate(policy));
        }
    }

    @Test void policyCannotMapEndpointToMissingCeiling() {
        assertThrows(IllegalArgumentException.class, () ->
                new DeploymentPolicy(Map.of(LOCAL, "missing"), BUDGETS, Set.of(Backend.LOCAL)));
    }

    @Test void oversizedFanOutIsRejected() {
        var steps = new HashMap<String, Step>();
        steps.put("ingest", step("document.v1", "summary.v1", Set.of()));
        for (int i = 0; i < 33; i++) {
            steps.put("child" + i, step("summary.v1", "analysis.v1", Set.of("ingest")));
        }
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> validate(config(steps, MODELS))).getMessage().contains("fan-out"));
    }
}
