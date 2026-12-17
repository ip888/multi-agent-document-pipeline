package io.github.ip888.docpipeline.pipeline;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.json.JsonMapper;

@Repository
public class PipelineRunRepository {

    private final JdbcClient jdbc;
    private final JsonMapper jsonMapper;

    public PipelineRunRepository(JdbcClient jdbc, JsonMapper jsonMapper) {
        this.jdbc = jdbc;
        this.jsonMapper = jsonMapper;
    }

    public void save(PipelineRun run) {
        jdbc.sql("""
                insert into pipeline_run (id, stage, state)
                values (:id, :stage, cast(:state as jsonb))
                on conflict (id) do update
                set stage = excluded.stage, state = excluded.state, updated_at = now()
                """)
                .param("id", run.getId())
                .param("stage", run.getStage().name())
                .param("state", jsonMapper.writeValueAsString(run))
                .update();
    }

    public Optional<String> findState(UUID id) {
        return jdbc.sql("select state::text from pipeline_run where id = :id")
                .param("id", id)
                .query(String.class)
                .optional();
    }

    public int failUnfinished(String reason) {
        return jdbc.sql("""
                update pipeline_run
                set stage = 'FAILED',
                    state = state || jsonb_build_object('stage', 'FAILED', 'failedStage', stage, 'error', :reason),
                    updated_at = now()
                where stage not in ('COMPLETED', 'FAILED')
                """)
                .param("reason", reason)
                .update();
    }
}
