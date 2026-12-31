# Scaling the document pipeline

## Phase 1 — bounded local execution (this PR)

One submitted document group (e.g. invoice, email and attachments) remains one pipeline run. Independent runs may execute concurrently; each run retains its ordered ingest, analysis, arithmetic verification and review stages.

- `pipeline.execution.workers`: default 1, allowed 1–4.
- `pipeline.execution.queue-capacity`: default 5, allowed 1–100.
- Overload retains the existing rejected-submission behavior, rather than allocating unbounded threads or queue memory.
- Submitted document lists and metadata maps are copied before enqueueing; the worker receives an immutable snapshot of each document.
- The maximum concurrent submitted pipelines bounds concurrent model requests from this executor (each stage currently makes synchronous requests). This does not enforce provider-wide limits across other services or instances.

The safe rollout default is deliberately unchanged. Tests use mock agents and notifier; do not use real financial data, paid models or live SMTP for load testing. This change does **not** make the queue durable or fix restart recovery. Final rejected reviews now fail at REVIEW without notification (overlaps PR #1; reconcile before integration). The notifier defaults to dry run (`emailSent: false`); only explicit `pipeline.notification.test-sink-enabled=true` with the local Mailpit-compatible endpoint on port 1025 is accepted. Tests mock all transport. Delivery retry/outbox is not implemented.

## Capacity-aware scaling: initial measured evidence

The unit-only run [52822821910](https://github.com/ip888/multi-agent-document-pipeline/actions/runs/52822821910) on commit `734618985013b30631f87187d204ef4af2bbd5bc` deliberately simulated a model service limited to two concurrent requests (1 ms artificial service latency per call). Persistence and notifier were mocked; 1,000/1,000 synthetic documents were verified per configuration, with no duplicate run identities.

| Workers | Batch elapsed (s) | Jobs/s | Peak model calls | p95 queue (ms) |
|---:|---:|---:|---:|---:|
| 1 | 4.312063 | 231.908 | 1 | 128.288 |
| 2 | 2.159977 | 462.968 | 2 | 63.970 |
| 4 | 2.158116 | 463.367 | 2 | 59.921 |

Doubling workers from 1 to 2 improved throughput in this controlled sample; adding two more workers did not materially increase throughput because the simulated dependency was saturated. These are single synthetic observations, not real inference or production throughput. The lesson is to scale workload execution and dependency capacity independently. More microVMs alone cannot resolve model, database, network, or API rate limits.

### Implementation and measurement gates

- Keep admission, worker concurrency, and shared model/API concurrency as separate configurable budgets. Default to conservative local limits. Across multiple replicas, a local semaphore is insufficient; use coordinated admission or explicit quota allocation and test it before claiming a global limit.
- Bound queue size, attempts and total deadlines. Respect provider retry-after where available; use bounded backoff with jitter and avoid retry amplification or duplicate effects. Release capacity on errors and cancellation.
- Measure accepted/rejected jobs, verified throughput, queue wait, model-slot wait and service time separately, p95 latency, retries, peak concurrency, and resource use. Compare worker counts across several modeled dependency capacities and failure profiles.
- For durable jobs, verify lease expiry, stale-worker fencing, checkpoint/replay and idempotency under crash and restart; for NanoVM, independently verify guest identity, cleanup and compatibility. No real external writes or model costs in synthetic tests.
- Preserve this evidence and its limitations in the technical article: capacity-aware scaling can avoid excess concurrency and wasted resources while keeping deterministic business verification and isolation. Do not infer cost savings or real speedups from mocks.

## Next gates (not yet implemented)

1. Persist input references and queue jobs in PostgreSQL. Atomically claim using SKIP LOCKED, lease and fencing token; persist stage checkpoints, retry budgets and stable idempotency keys. Verify restart recovery, concurrent claims and stale-worker rejection. Retain fail-closed review and dry-run defaults; use a transactional outbox with a test sink and explicit delivery policy (not an exactly-once SMTP promise).
2. Introduce an execution backend contract with the local executor as default. Add optional NanoVM adapter for trusted prepared idle environments. Keep workflow state outside guests; inject a unique run identity after restore, and reconnect dependencies. Avoid snapshotting credentials, active external calls, DB transactions or tenant data.
3. Evaluate whole-pipeline forks for independent document groups and stage worker fan-out/fan-in as separate modes. Persist immutable artifacts and deterministic arithmetic evidence. Ensure quotas, isolation, bounded retries, backpressure and duplicate suppression.
4. Extend the new `PipelineScalingTest` matrix (1/2/4 workers over 50/100/1000 independent synthetic documents; two-slot simulated model, 1 ms artificial latency per call, bounded producer window of 32, mocked persistence and notifier) with real durable-queue crash/recovery and load checks. The unit test prints batch throughput, p95 queue and run latency, peak concurrent model calls and verified completions. Existing unit tests cover overload and failed review. Record throughput, latency, queue delay, peak active work, resource bounds and correctness. Real-model and KVM tests are separate hardware-specific gates; no extrapolation from mocks.

NanoVM remains an optional, independently released execution layer; no required vendor service. No performance claims until reproducible measurements. The synthetic matrix cannot establish real inference throughput, database durability or production resource use.

## Phase 2a — durable storage foundation (candidate, not active execution)

The merged baseline `44fe419efb4beede5b8fd6ee35b190eefe3858bf` is being measured separately in [real-LLM batch run 52895962655](https://github.com/ip888/multi-agent-document-pipeline/actions/runs/52895962655). This branch does not change that workload, its runner or the local API. The prior combined CI passed one real full-pipeline synthetic receipt with default dry-run. The 50/100/200 batch sizes are targets, not completion counts.

V2 creates a separate PostgreSQL job table and transaction-scoped enqueue, claim, checkpoint, retry and exhausted-lease sweep primitives. UUID input/checkpoint references and SHA-256 digests are opaque identifiers; a trusted artifact repository must still enforce authorization, immutability, size and digest before resolution. Idempotency is scoped to the local database, not a multi-tenant guarantee. A bounded lease issues a fresh monotonic fence on each claim; checkpoint and retry check the fence and database clock after locking the row. The latest checkpoint reference advances monotonically and identical replays are accepted. An exhausted job becomes DEAD, never an approved financial result. All operations use invoker privileges and are intended only for internal application access. Commit the short claim transaction before execution.

The CI contract uses a separate disposable PostgreSQL database on the existing standard runner; it checks concurrent claims on different connections, expiry/reclaim, stale fences, checkpoint replay, delayed retry and exhaustion. No model or SMTP calls in the storage test. This is not yet Testcontainers coverage or an application restart test. Do not call these functions from the active API until the artifact store, transactional admission/queue cap, lease renewal, durable dispatcher and fenced terminal result/checkpoint wiring are implemented and reviewed. Review rejection must remain fail-closed and notification dry-run; no live delivery or exactly-once SMTP claim. Add fault/restart tests and configuration/resource coordination in subsequent small PRs. The existing local executor stays the default.

### Lease heartbeat (candidate)

The storage-only renewal primitive locks the row before consulting the database clock, refuses expired, stale or terminal claims, and never shortens an existing valid lease. Requested renewal horizon is bounded to 1–900 seconds and does not increment the attempt fence. A worker must cancel or discard its work if renewal fails; this is not a distributed scheduler, automatic heartbeat service or a guarantee of a maximum job lifetime. Future dispatcher must enforce an absolute execution deadline and use short transactions. Real PostgreSQL CI covers current/stale/expired/terminal and missing claims, extending a lease and non-shortening renewal. No active API wiring. Independent review and exact-head CI required.
