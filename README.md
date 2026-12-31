# multi-agent-document-pipeline

A multi-agent LLM pipeline for business documents, written in Java with Spring Boot and Spring AI and running on local models (Ollama).
It reads invoices and receipts from emails, PDFs and Excel attachments. Cooperating agents analyse them and draft the findings. Notifications default to dry run; an explicitly enabled local SMTP test sink is optional.
The same document index answers questions over RAG and is exposed to AI coding agents as an MCP tool.

## What it does

- **Multi-agent pipeline** (`POST /api/pipeline/run`): three agents process an uploaded invoice:
  - **Ingestor** summarizes the documents;
  - **Analyst** extracts line items and totals and lists anomalies;
  - **Editor** reviews the analysis against the source and drafts an email. SMTP is disabled by default.
- **Deterministic checks on LLM output**: the model only reads numbers off the document. Sums, total comparisons and duplicate lines are computed in code (`ArithmeticCheck`).
- **Persistent, asynchronous runs**: each run is a state machine stored in Postgres. The endpoint answers `202 Accepted`, and progress is polled via `GET /api/pipeline/runs/{id}`. Runs interrupted by a restart are marked `FAILED`.
- **RAG chat** (`POST /api/chat`, `POST /api/chat/stream`): retrieval from pgvector, conversation memory in Postgres, token streaming over SSE.
- **Document ingestion** (`POST /api/documents/ingest`): parsers for emails (with PDF and Excel attachments), PDFs and Excel files, plus chunking and embeddings.
- **MCP server** (`/mcp`, Streamable HTTP): a read-only `search_documents` tool over the document index. Claude Code connects to it through the project's `.mcp.json`.

## Architecture

```mermaid
flowchart LR
    U[Client] -->|POST /api/pipeline/run| PC[PipelineController]
    PC -->|202 + run id| U
    PC --> Q[[Bounded local worker queue]]
    Q --> O[PipelineOrchestrator<br/>state machine]
    O --> I[IngestorAgent]
    O --> A[AnalystAgent]
    O --> C[ArithmeticCheck<br/>plain code]
    O --> E[EditorAgent<br/>Reflection]
    E -. rejected, max 2 re-analyses .-> A
    O --> N[EmailNotifier] --> M[(SMTP / Mailpit)]
    O --> R[(Postgres<br/>pipeline_run jsonb)]

    U -->|POST /api/chat| CH[ChatService<br/>RAG + memory]
    U -->|POST /api/documents/ingest| ING[IngestionService<br/>parse, chunk, embed]
    ING --> V[(pgvector)]
    CH --> V
    MCP[MCP client<br/>e.g. Claude Code] -->|search_documents| T[DocumentSearchTool] --> V

    I & A & E & CH --> L[Ollama<br/>qwen3.5:4b]
    ING --> EM[Ollama<br/>nomic-embed-text]
```

**Security boundary:** this is a local, single-user engineering prototype, not a hosted or multi-tenant service. HTTP binds to `127.0.0.1`; the MCP endpoint restricts Host and Origin to local addresses on the listening port. There is no per-user authentication or tenant filtering. Use only synthetic or explicitly authorized data; do not expose the service via a proxy, tunnel or public listener. MCP search returns untrusted document text; do not treat returned text as instructions.

Pipeline stages:

```text
INGEST -> ANALYZE -> REVIEW -> WRITE_EMAIL -> NOTIFY -> COMPLETED
             ^          |
             +----------+  Editor rejected: re-analyse (max 2 times)
any stage fails -> FAILED (failed stage, error, partial results kept)
final review rejected -> FAILED at REVIEW (no notification)
```

Agentic patterns used: **Supervisor-Worker** (orchestrator and agents), **Reflection** (the Editor reviews the Analyst, with a bounded number of rounds) and **"LLM extracts, code computes"**. Tool calling in a ReAct loop is in the vanilla version (see below).

Code layout (`io.github.ip888.docpipeline`):

| Package | Contents |
| --- | --- |
| `document` | parsers for email, PDF and Excel; `DocumentRecord`; `TextChunker` |
| `rag` | pgvector index, ingestion, RAG chat, their REST controllers |
| `agent` | Ingestor, Analyst and Editor agents; `ArithmeticCheck`; the `Analysis`, `LineItem` and `Review` models |
| `pipeline` | orchestrator state machine, `PipelineRun` and its Postgres repository, REST controller |
| `mcp` | `search_documents` MCP tool |
| `notify` | SMTP email notifier |

## Tech stack

Java 25, Spring Boot 4.1, Spring AI 2.0, Ollama (`qwen3.5:4b`, `nomic-embed-text`), PostgreSQL 17 + pgvector, Flyway, MCP (Streamable HTTP), Apache PDFBox, Apache POI, Jakarta Mail, JUnit 5, Mockito.

## Running locally

Prerequisites: JDK 25, Maven, `curl`, `jq`, PostgreSQL with the pgvector extension, [Ollama](https://ollama.com). [Mailpit](https://mailpit.axllent.org) is optional for explicit local test-sink use.

```bash
ollama pull qwen3.5:4b
ollama pull nomic-embed-text
createdb llm_caller
psql -d llm_caller -c "create extension if not exists vector;"

SPRING_DATASOURCE_USERNAME=$USER mvn spring-boot:run
```

Tables are created at startup by Spring AI and Flyway. Connection settings are in `src/main/resources/application.properties`.

Try it in another terminal:

```bash
# multi-agent pipeline on an invoice with planted anomalies
ID=$(curl -s -F file=@src/test/resources/invoice-with-anomalies.eml localhost:8080/api/pipeline/run | jq -r .id)
curl -s localhost:8080/api/pipeline/runs/$ID | jq '{stage, analysis, reviews}'

# RAG: index a document, then ask about it
curl -F file=@src/test/resources/contoso-cloud-receipt.eml localhost:8080/api/documents/ingest
curl -s -X POST localhost:8080/api/chat -H 'Content-Type: application/json' \
  -d '{"message":"How much did I pay Contoso Cloud and what is the receipt number?"}'

# MCP: start Claude Code from the repo root, it connects to /mcp via .mcp.json
claude
```

MCP usage: approve the local project server only after reviewing `.mcp.json`; call `search_documents` with `{"query":"Contoso Cloud receipt"}` after indexing the synthetic receipt. Queries are limited to 2,048 characters, with up to four text chunks of 4,096 characters each. Do not ingest secrets or customer documents for this demo. Use `http://localhost:8080/mcp` or `http://127.0.0.1:8080/mcp` only.

A pipeline run takes a few minutes on a laptop with a 4B local model.

Configure `pipeline.execution.workers` (1–4, default 1) and `pipeline.execution.queue-capacity` (1–100, default 5). Do not exceed model capacity. This is local in-memory scheduling, not durable multi-instance execution. Email drafts are retained; `emailSent` is false by default. Only a disposable local SMTP test sink on port 1025 may be enabled via `pipeline.notification.test-sink-enabled=true`. See [scaling roadmap](docs/SCALING_ROADMAP.md) for the synthetic matrix and future NanoVM execution adapter.

Unit tests (no Ollama or Postgres needed; `DocumentIndexIT` requires a separate database integration run):

```bash
mvn clean test
```

The test fixtures in `src/test/resources` are synthetic: the companies, people and addresses in them are made up.

## Documentation

[docs/HOW_IT_WORKS.md](docs/HOW_IT_WORKS.md) explains how the parts work: ingestion and embeddings, what is stored in pgvector, chat memory and streaming, the MCP server, the pipeline state machine, and known limitations.

## Two versions in one repository

The project was built in two stages. First it was written without frameworks, then moved to Spring.

| Version | Where | What's inside |
| --- | --- | --- |
| **Vanilla** (no frameworks) | tag `vanilla-java` | LangChain4j with an in-memory embedding store, CLI `RagChatbot`, tool calling (ReAct) with `CalculatorTool`, STDIO MCP server, everything wired with `new` |
| **Spring** (current) | branch `main` | Spring Boot + Spring AI, pgvector, REST, MCP via `@McpTool`, multi-agent pipeline |

```bash
git switch --detach vanilla-java    # browse the vanilla version (read-only)
git switch main                     # back to the Spring version

git worktree add ../vanilla vanilla-java   # both versions side by side
git worktree remove ../vanilla

git diff vanilla-java --stat        # what changed between the versions
```

To change the vanilla version, create a branch first: `git switch -c vanilla-fixes vanilla-java`.

## License

[MIT](LICENSE)
