package io.github.ip888.docpipeline.pipeline;

import io.github.ip888.docpipeline.DocumentPipelineApplication;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes = DocumentPipelineApplication.class)
class DurableStageExecutionIT {
    @Autowired DurableStageExecutor worker;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;

    @Test
    void realStagesResumeAfterRelinquishedClaimAndCommitOneResult() throws Exception {
        assertEquals("jdbc:postgresql://127.0.0.1:55432/pipeline_ci",
                System.getenv("SPRING_DATASOURCE_URL"), "Disposable CI database required");
        assertEquals("false", System.getenv("PIPELINE_NOTIFICATION_TEST_SINK_ENABLED"));
        assertEquals("http://127.0.0.1:11434", System.getenv("SPRING_AI_OLLAMA_BASE_URL"));
        UUID batch = UUID.randomUUID(), id = UUID.randomUUID();
        String config = DurableStageExecutor.hash(("test-v1-" + batch).getBytes(StandardCharsets.UTF_8));
        byte[] input = ("""
                From: billing@example.invalid
                To: accounts@example.invalid
                Subject: Synthetic durable stage invoice
                MIME-Version: 1.0
                Content-Type: text/plain; charset=UTF-8

                Synthetic durable stage invoice
                Currency: USD
                Item | Quantity | Unit price | Amount
                Storage | 2 | 1.25 | 2.50
                Network | 3 | 0.80 | 2.40
                Compute | 4 | 1.25 | 5.00
                Support | 1 | 2.10 | 2.10
                Backup | 2 | 1.75 | 3.50
                Tax: 0.00
                Total: 15.50
                Amount due: 15.50
                """).getBytes(StandardCharsets.UTF_8);
        assertEquals(batch, jdbc.sql("select pipeline_batch_create(:batch,1,:config,3)")
                .param("batch", batch).param("config", config).query(UUID.class).single());
        assertEquals(id, jdbc.sql("select pipeline_batch_put(:batch,1,:id,:input,:hash)")
                .param("batch", batch).param("id", id).param("input", input)
                .param("hash", DurableStageExecutor.hash(input)).query(UUID.class).single());
        assertEquals(1, jdbc.sql("select pipeline_batch_seal(:batch)").param("batch", batch)
                .query(Integer.class).single());
        var initial = worker.claim(config, 900).orElseThrow();
        assertEquals(id, initial.id());
        assertEquals(DurableStageExecutor.Outcome.CHECKPOINTED, worker.advance(initial));
        var first = worker.refresh(initial).orElseThrow();
        assertEquals(1, first.sequence());
        var saved = checkpoint(id);
        assertEquals(Stage.ANALYZE, saved.nextStage());
        assertEquals(DurableStageExecutor.Outcome.LEASE_LOST, worker.advance(initial));
        // Real DB relinquishment, not a process crash or forced database clock.
        assertTrue(jdbc.sql("select pipeline_job_retry(:id,:fence,0)")
                .param("id", id).param("fence", first.fence()).query(Boolean.class).single());
        var resumed = worker.claim(config, 900).orElseThrow();
        assertEquals(first.fence() + 1, resumed.fence());
        assertEquals(1, resumed.sequence());
        assertEquals(DurableStageExecutor.Outcome.LEASE_LOST, worker.advance(first));
        assertEquals(DurableStageExecutor.Outcome.CHECKPOINTED, worker.advance(resumed));
        assertEquals(Stage.REVIEW, checkpoint(id).nextStage());
        assertEquals(saved.summary(), checkpoint(id).summary());
        for (int i = 0; i < 8; i++) {
            var cursor = worker.refresh(resumed);
            if (cursor.isEmpty()) break;
            assertNotEquals(DurableStageExecutor.Outcome.LEASE_LOST, worker.advance(cursor.get()));
        }
        var result = checkpoint(id);
        assertEquals(Stage.COMPLETED, result.nextStage(), "Real inference must pass final review");
        assertEquals(0, new BigDecimal("15.50").compareTo(result.analysis().statedTotal()));
        assertEquals(0, new BigDecimal("15.50").compareTo(result.analysis().statedAmountDue()));
        var tuples = result.analysis().lineItems().stream().map(i -> i.item().strip() + "|"
                + i.quantity().stripTrailingZeros().toPlainString() + "|"
                + i.unitPrice().stripTrailingZeros().toPlainString() + "|"
                + i.amount().stripTrailingZeros().toPlainString()).sorted().toList();
        assertEquals(java.util.List.of("Backup|2|1.75|3.5", "Compute|4|1.25|5",
                "Network|3|0.8|2.4", "Storage|2|1.25|2.5", "Support|1|2.1|2.1"), tuples);
        assertTrue(result.reviews().getLast().approved());
        assertFalse(result.emailSent());
        assertFalse(result.draft().isBlank());
        assertEquals("RESULT_RECORDED", jdbc.sql("select disposition from pipeline_job_result where job_id=:id")
                .param("id", id).query(String.class).single());
        assertEquals(1L, jdbc.sql("select count(*) from pipeline_job_result where job_id=:id")
                .param("id", id).query(Long.class).single());
        assertTrue(worker.claim(config, 900).isEmpty());
        System.out.println("PASS real Java stage checkpoint, fenced relinquish/reclaim, resume and one dry-run terminal result; not process crash");

        // Persist a validly hashed but incompatible schema through the real SQL API.
        // The application must reject it, not silently restart or record success.
        UUID badBatch = UUID.randomUUID(), badId = UUID.randomUUID();
        assertEquals(badBatch, jdbc.sql("select pipeline_batch_create(:batch,1,:config,3)")
                .param("batch", badBatch).param("config", config).query(UUID.class).single());
        assertEquals(badId, jdbc.sql("select pipeline_batch_put(:batch,1,:id,:input,:hash)")
                .param("batch", badBatch).param("id", badId).param("input", input)
                .param("hash", DurableStageExecutor.hash(input)).query(UUID.class).single());
        assertEquals(1, jdbc.sql("select pipeline_batch_seal(:batch)").param("batch", badBatch)
                .query(Integer.class).single());
        var bad = worker.claim(config, 900).orElseThrow();
        assertEquals(badId, bad.id());
        var incompatible = new DurableStageExecutor.Checkpoint(99, badId, bad.inputHash(),
                config, 1, Stage.ANALYZE, "synthetic incompatible schema", null,
                java.util.List.of(), null, false);
        byte[] invalid = json.writeValueAsBytes(incompatible);
        assertTrue(jdbc.sql("select pipeline_batch_save_checkpoint(:id,:fence,1,:payload,:hash)")
                .param("id", badId).param("fence", bad.fence()).param("payload", invalid)
                .param("hash", DurableStageExecutor.hash(invalid)).query(Boolean.class).single());
        var badCursor = worker.refresh(bad).orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> worker.advance(badCursor));
        assertEquals(1, worker.refresh(bad).orElseThrow().sequence());
        assertEquals(0L, jdbc.sql("select count(*) from pipeline_job_result where job_id=:id")
                .param("id", badId).query(Long.class).single());
        System.out.println("PASS incompatible persisted checkpoint rejected without terminal result");
    }

    private DurableStageExecutor.Checkpoint checkpoint(UUID id) {
        byte[] bytes = jdbc.sql("select payload from pipeline_batch_checkpoint where job_id=:id")
                .param("id", id).query((rs,n) -> rs.getBytes(1)).single();
        return json.readValue(bytes, DurableStageExecutor.Checkpoint.class);
    }
}
