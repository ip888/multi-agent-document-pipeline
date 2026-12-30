# Scaling the document pipeline

## Phase 1 — bounded local execution (this PR)

One submitted document group (e.g. invoice, email and attachments) remains one pipeline run. Independent runs may execute concurrently; each run retains its ordered ingest, analysis, arithmetic verification and review stages.

- `pipeline.execution.workers`: default 1, allowed 1–4.
- `pipeline.execution.queue-capacity`: default 5, allowed 1–100.
- Overload retains the existing rejected-submission behavior, rather than allocating unbounded threads or queue memory.
- Submitted document lists are copied before enqueueing. Do not mutate the contents of document records after submission.
- The maximum concurrent submitted pipelines bounds concurrent model requests from this executor (each stage currently makes synchronous requests). This does not enforce provider-wide limits across other services or instances.

The safe rollout default is deliberately unchanged. Tests use mock agents and notifier; do not use real financial data, paid models or live SMTP for load testing. This change does **not** make the queue durable or fix restart recovery. Existing notification behavior is unchanged; disable live SMTP before experimenting.

## Next gates (not yet implemented)

1. Persist input references and queue jobs in PostgreSQL. Atomically claim using SKIP LOCKED, lease and fencing token; persist stage checkpoints, retry budgets and stable idempotency keys. Verify restart recovery, concurrent claims and stale-worker rejection. A rejected financial review must not be a successful result. Make notification dry-run by default; use a transactional outbox with a test sink and explicit delivery policy (not an exactly-once SMTP promise).
2. Introduce an execution backend contract with the local executor as default. Add optional NanoVM adapter for trusted prepared idle environments. Keep workflow state outside guests; inject a unique run identity after restore, and reconnect dependencies. Avoid snapshotting credentials, active external calls, DB transactions or tenant data.
3. Evaluate whole-pipeline forks for independent document groups and stage worker fan-out/fan-in as separate modes. Persist immutable artifacts and deterministic arithmetic evidence. Ensure quotas, isolation, bounded retries, backpressure and duplicate suppression.
4. Benchmark 1/2/4 workers over 50/100/1000 synthetic jobs with mock LLM, including overload and crash/recovery. Record throughput, latency, queue delay, peak active work, resource bounds and correctness. Real-model and KVM tests are separate hardware-specific gates; no extrapolation from mocks.

NanoVM remains an optional, independently released execution layer; no required vendor service. No performance claims until reproducible measurements.
