package io.github.ip888.docpipeline.pipeline;

import io.github.ip888.docpipeline.agent.Analysis;
import io.github.ip888.docpipeline.agent.Review;
import io.github.ip888.docpipeline.agent.SourceInvoiceCheck;
import io.github.ip888.docpipeline.rag.IngestionService;
import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Explicit single-step worker API for the local durable EML profile.
 * Not an automatic dispatcher; callers must reserve actual resource slots,
 * enforce a deadline and stop on lost lease. Never invoke inside a transaction.
 * No notification, legacy run table writes or implicit provider switching.
 */
@Service
public class DurableStageExecutor {
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final IngestionService ingestion;
    private final PipelineOrchestrator orchestrator;
    private static final int VERSION = 1;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DurableStageExecutor.class);

    public DurableStageExecutor(JdbcClient jdbc, JsonMapper json,
            IngestionService ingestion, PipelineOrchestrator orchestrator) {
        this.jdbc = jdbc;
        this.json = json;
        this.ingestion = ingestion;
        this.orchestrator = orchestrator;
    }

    public record Claim(UUID id, long fence, int sequence, String inputHash, String configHash) {}
    public enum Outcome { CHECKPOINTED, FINISHED, LEASE_LOST }

    public record Checkpoint(int version, UUID jobId, String inputHash, String configHash,
            int sequence, Stage nextStage, String summary, Analysis analysis,
            List<Review> reviews, String draft, boolean emailSent) {}

    public Optional<Claim> claim(String configHash, int seconds) {
        requireOutsideTransaction();
        return jdbc.sql("select id,fence,checkpoint_seq,input_sha256,config_sha256 from pipeline_batch_claim(:config,:seconds)")
                .param("config", configHash).param("seconds", seconds)
                .query((rs, n) -> new Claim(rs.getObject(1, UUID.class), rs.getLong(2),
                        rs.getInt(3), rs.getString(4), rs.getString(5))).optional();
    }

    public boolean renew(Claim claim, int seconds) {
        requireOutsideTransaction();
        return jdbc.sql("select pipeline_job_renew(:id,:fence,:seconds)")
                .param("id", claim.id()).param("fence", claim.fence()).param("seconds", seconds)
                .query(Boolean.class).single();
    }

    /** Refresh the committed cursor without acquiring another attempt fence. */
    public Optional<Claim> refresh(Claim claim) {
        requireOutsideTransaction();
        return jdbc.sql("""
                select id,fence,checkpoint_seq,input_sha256,config_sha256
                from pipeline_job where id=:id and fence=:fence and status='LEASED'
                    and lease_until>clock_timestamp()
                """).param("id", claim.id()).param("fence", claim.fence())
                .query((rs, n) -> new Claim(rs.getObject(1, UUID.class), rs.getLong(2),
                        rs.getInt(3), rs.getString(4), rs.getString(5))).optional();
    }

    public Outcome advance(Claim claim) throws Exception {
        requireOutsideTransaction();
        if (!refresh(claim).filter(claim::equals).isPresent()) return Outcome.LEASE_LOST;
        if (!renew(claim, 900)) return Outcome.LEASE_LOST;
        byte[] input = read("select pipeline_batch_read_input(:id,:fence)", claim);
        if (input == null) return Outcome.LEASE_LOST;
        if (!hash(input).equals(claim.inputHash())) throw new IllegalStateException("Input digest mismatch");

        // The only enabled input format in this explicit worker is a trusted EML artifact.
        var documents = ingestion.parse(new ByteArrayInputStream(input), "durable-invoice.eml");
        if (documents.isEmpty()) throw new IllegalArgumentException("Empty durable input");
        PipelineRun run = new PipelineRun(claim.id(), documents);
        if (claim.sequence() > 0) {
            byte[] bytes = read("select pipeline_batch_read_checkpoint(:id,:fence)", claim);
            if (bytes == null) throw new IllegalStateException("Missing durable checkpoint or lease lost");
            Checkpoint checkpoint = json.readValue(bytes, Checkpoint.class);
            validate(checkpoint, claim);
            run.setStage(checkpoint.nextStage());
            run.setSummary(checkpoint.summary());
            run.setAnalysis(checkpoint.analysis());
            run.getReviews().addAll(checkpoint.reviews());
            run.setEmailDraft(checkpoint.draft());
            if (run.getStage().isTerminal()) return finish(claim, checkpoint, bytes, run);
        }
        if (!renew(claim, 900)) return Outcome.LEASE_LOST;
        Stage executing = run.getStage();
        log.info("Durable stage start job={} fence={} seq={} stage={}", claim.id(), claim.fence(), claim.sequence(), executing);
        try {
            run.setStage(orchestrator.executeDurableStage(run));
        } catch (IllegalStateException ex) {
            // Only explicit exhausted negative REVIEW is terminalized here.
            // Infrastructure errors propagate; the caller must defer/reclaim safely.
            if (executing != Stage.REVIEW || run.getReviews().size() != 3
                    || run.getReviews().getLast().approved()) throw ex;
            run.setStage(Stage.FAILED);
        }

        int next = Math.addExact(claim.sequence(), 1);
        Checkpoint cp = new Checkpoint(VERSION, claim.id(), claim.inputHash(), claim.configHash(),
                next, run.getStage(), run.getSummary(), run.getAnalysis(),
                List.copyOf(run.getReviews()), run.getEmailDraft(), false);
        Claim advanced = new Claim(claim.id(), claim.fence(), next, claim.inputHash(), claim.configHash());
        validate(cp, advanced);
        byte[] payload = json.writeValueAsBytes(cp);
        boolean saved = jdbc.sql("select pipeline_batch_save_checkpoint(:id,:fence,:seq,:payload,:hash)")
                .param("id", claim.id()).param("fence", claim.fence()).param("seq", next)
                .param("payload", payload).param("hash", hash(payload)).query(Boolean.class).single();
        if (!saved) return Outcome.LEASE_LOST;
        log.info("Durable checkpoint job={} fence={} seq={} next={}", claim.id(), claim.fence(), next, cp.nextStage());
        // Return to caller at every stage boundary. Reclaim/refresh the sequence before
        // advancing. Terminal checkpoint is committed before a separate result commit.
        if (run.getStage().isTerminal()) return finish(advanced, cp, payload, run);
        return Outcome.CHECKPOINTED;
    }

    private Outcome finish(Claim claim, Checkpoint cp, byte[] bytes, PipelineRun run) {
        if (cp.nextStage() == Stage.COMPLETED
                && !SourceInvoiceCheck.check(run.getDocuments(), cp.analysis()).isEmpty()) {
            throw new IllegalStateException("Terminal source validation rejected");
        }
        String disposition = cp.nextStage() == Stage.FAILED ? "REVIEW_REJECTED" : "RESULT_RECORDED";
        return jdbc.sql("select pipeline_job_finish(:id,:fence,:seq,:disposition,:payload,:hash)")
                .param("id", claim.id()).param("fence", claim.fence()).param("seq", claim.sequence())
                .param("disposition", disposition).param("payload", bytes).param("hash", hash(bytes))
                .query(Boolean.class).single() ? Outcome.FINISHED : Outcome.LEASE_LOST;
    }

    static void validate(Checkpoint cp, Claim claim) {
        if (cp == null || cp.version() != VERSION || !claim.id().equals(cp.jobId())
                || !Objects.equals(claim.inputHash(), cp.inputHash())
                || !Objects.equals(claim.configHash(), cp.configHash())
                || claim.sequence() != cp.sequence() || cp.sequence() < 1 || cp.sequence() > 10
                || cp.nextStage() == null || cp.nextStage() == Stage.INGEST
                || cp.summary() == null || cp.summary().isBlank() || cp.reviews() == null
                || cp.reviews().size() > 3 || cp.reviews().stream().anyMatch(r -> r == null || r.issues() == null)
                || cp.emailSent()) throw new IllegalArgumentException("Incompatible durable checkpoint");
        int reviews = cp.reviews().size();
        boolean approved = reviews > 0 && cp.reviews().getLast().approved();
        if (reviews > 1 && cp.reviews().subList(0, reviews - 1).stream().anyMatch(Review::approved))
            throw new IllegalArgumentException("Invalid review history");
        boolean valid = switch (cp.nextStage()) {
            case ANALYZE -> !approved && reviews < 3 && cp.sequence() == 1 + 2 * reviews
                    && (reviews == 0 ? cp.analysis() == null : cp.analysis() != null) && cp.draft() == null;
            case REVIEW -> !approved && reviews < 3 && cp.sequence() == 2 + 2 * reviews
                    && cp.analysis() != null && cp.draft() == null;
            case WRITE_EMAIL -> approved && cp.sequence() == 1 + 2 * reviews
                    && cp.analysis() != null && cp.draft() == null;
            case NOTIFY -> approved && cp.sequence() == 2 + 2 * reviews
                    && cp.analysis() != null && cp.draft() != null && !cp.draft().isBlank();
            case COMPLETED -> approved && cp.sequence() == 3 + 2 * reviews
                    && cp.analysis() != null && cp.draft() != null && !cp.draft().isBlank();
            case FAILED -> !approved && reviews == 3 && cp.sequence() == 7
                    && cp.analysis() != null && cp.draft() == null;
            default -> false;
        };
        if (!valid) throw new IllegalArgumentException("Invalid checkpoint transition");
    }

    private byte[] read(String sql, Claim claim) {
        return jdbc.sql(sql).param("id", claim.id()).param("fence", claim.fence())
                .query((rs, n) -> Optional.ofNullable(rs.getBytes(1))).single().orElse(null);
    }

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void requireOutsideTransaction() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Durable stage calls require short independent transactions");
    }
}
