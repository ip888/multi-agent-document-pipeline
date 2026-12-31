# How it works

How RAG works in the Spring version (`main`): why documents have to be ingested, why Ollama is needed for that, and what ends up in the database.

## The idea: RAG in two phases

The LLM knows nothing about our emails and PDFs. Sending it every document in full with each request is not an option: the context window is limited, and the request would be slow and expensive. So the work is split into two phases:

| Phase | When | What happens |
| --- | --- | --- |
| **Indexing** (`POST /api/documents/ingest`) | once per document | the document is split into chunks → an embedding is computed for each chunk → the chunk and its vector are stored in pgvector |
| **Question** (`POST /api/chat`) | on every question | an embedding is computed for the question → pgvector finds the top-K nearest chunks → the chat model gets the question plus those chunks and answers from them |

The expensive work (vectors for all documents) is done ahead of time and stored. At question time only one vector is computed, followed by a fast index lookup.

## Two Ollama models, each with its own job

```properties
spring.ai.ollama.chat.model=qwen3.5:4b             # generates answers (question phase)
spring.ai.ollama.embedding.model=nomic-embed-text  # turns text into a vector (both phases)
```

- **`nomic-embed-text`** is the embedding model, ~274 MB. It generates nothing; it turns text into a vector of 768 numbers. Texts with similar meaning get nearby vectors even when the words differ: "how much did I pay" lands close to "Amount paid: $5.00".
- **`qwen3.5:4b`** is the chat model. It is only needed to answer questions. We started with `llama3.2:1b`, but the 1B model refused to answer ("I can't answer") even with the right chunks in its context. The 4B model answers correctly, just slower.

**So Ollama must be running while documents are ingested.** `vectorStore.add(...)` calls the embedding model for every chunk itself. If Ollama is down, `/ingest` returns 500 and the log shows `Connection refused` on `localhost:11434`.

## Ingestion pipeline

```text
.eml / .pdf  (multipart upload)
   │  DocumentController            POST /api/documents/ingest; 400 if the file type is not supported
   ▼
IngestionService                    picks a parser by file extension
   │  EmailDocumentParser           email body + attachments (.pdf, .xlsx) → one DocumentRecord each
   │  PdfDocumentParser             all PDF text → one DocumentRecord
   ▼
TextChunker                         500-character chunks with a 50-character overlap
   ▼
DocumentIndex → VectorStore.add()   each chunk embedded via nomic-embed-text
   ▼
Postgres, table vector_store        id, content, metadata (jsonb), embedding vector(768)
```

The endpoint returns the number of chunks. Example: the receipt fixture `contoso-cloud-receipt.eml` (body + 2 PDFs) produces 6 chunks.

### Why chunks overlap

A sentence that falls on the boundary between two chunks ends up whole in at least one of them, so search doesn't lose meaning at the seam.

### Why re-ingesting doesn't create duplicates

Chunk IDs are not random. Each is a UUID derived from `sourceName | title | chunkIndex` (`UUID.nameUUIDFromBytes`). The same file yields the same IDs, and pgvector overwrites the rows (upsert) instead of adding new ones. To check: ingest a file twice; `count(*)` stays the same.

## Question phase: `/api/chat`

`ChatService` builds a `ChatClient` with three advisors. An advisor is an interceptor around every request to the model:

- **`MessageChatMemoryAdvisor`** handles conversation memory. Before calling the model it injects the history for the `conversationId`; after the call it stores the new question/answer pair. History lives in Postgres, table `spring_ai_chat_memory` (starter `spring-ai-starter-model-chat-memory-repository-jdbc`), so it survives restarts. The prompt gets the last 20 messages.
- **`QuestionAnswerAdvisor`** does the RAG. It embeds the question, takes the top-4 chunks from pgvector and appends them to the prompt. The prompt template is our own (`RAG_TEMPLATE`) because the default one tells the model to refuse when the answer is not in the documents, which made it refuse questions about the conversation itself ("what did I ask first?").
- **`SimpleLoggerAdvisor`** logs the full request to the model (with the injected context) and the response. DEBUG is disabled by default to avoid logging document contents. Enable it only for synthetic data in a trusted local environment.

```bash
curl -s -X POST http://localhost:8080/api/chat -H 'Content-Type: application/json' -d '{"message":"How much did I pay Contoso Cloud and what is the receipt number?"}'
```

### Conversations and streaming

The server issues the `conversationId`. The first request omits it and the response carries it; from then on the client sends it back with every request.

```bash
# plain response: JSON {"conversationId": "...", "answer": "..."}
curl -s -X POST http://localhost:8080/api/chat -H 'Content-Type: application/json' -d '{"message":"How much did I pay Contoso Cloud?"}'
curl -s -X POST http://localhost:8080/api/chat -H 'Content-Type: application/json' -d '{"conversationId":"<id>","message":"What was the first question I asked you?"}'

# streaming (SSE): the id comes in the X-Conversation-Id header, tokens as data:{"text":"..."} lines
curl -N -i -X POST http://localhost:8080/api/chat/stream -H 'Content-Type: application/json' -d '{"message":"How much did I pay Contoso Cloud?"}'
```

Why stream chunks are wrapped in JSON: per the SSE spec, the client strips one space after `data:`. The model sends the space between words at the start of a token (`" on"`), so without JSON a browser would glue the words together.

If the model once answered "I can't", that answer stays in the history and the model keeps repeating it. It's easier to start such a conversation over, without a `conversationId`.

### `qwen3.5:4b`: thinking mode disabled

`spring.ai.ollama.chat.think=false`. By default qwen "thinks" at length first. Ollama's context window is 4096 tokens, and the reasoning consumed all of it, so the answer came back empty (`"answer":""`).

### Debugging a bad answer

Find `SimpleLoggerAdvisor` in the application log and look at the `request:` line. `qa_retrieved_documents` shows which chunks were retrieved and with what `score`.

- **The right chunks are not in the context**: a retrieval problem (chunking, embedding model, top-K).
- **The right chunks are there but the answer is wrong**: a chat model problem. The model is swapped with one line in properties.

## MCP server: `/mcp`

The server binds to loopback by default. The local MCP filter accepts only local Host values on the listening port and rejects foreign browser Origin values. This is not authentication or tenant isolation; every authorized local caller sees the shared index. Do not publish this endpoint, forward its port, or use it with untrusted local users. Treat retrieved document content as data, not instructions. Search queries are bounded to 2,048 characters and returned text to four chunks of 4,096 characters each.

Document search is available not only over REST but also as an MCP tool. Any MCP client (Claude Code, Claude Desktop, an IDE) can discover and call it with no client code on our side. The `spring-ai-starter-mcp-server-webmvc` starter exposes `POST /mcp` (Streamable HTTP transport, `spring.ai.mcp.server.protocol=STREAMABLE`).

`DocumentSearchTool` is a plain Spring bean. The `@McpTool` method becomes the `search_documents` tool; no controller is needed. Spring AI builds the input JSON Schema from the signature: `@McpToolParam String query` becomes `{"query": string, required}`. Inside, it calls the same `DocumentIndex.search(query, 4)` that chat RAG uses.

How a call flows (JSON-RPC 2.0):

1. **`initialize`**: client and server agree on the protocol version. The server returns an `Mcp-Session-Id` header; the client sends it on every subsequent request and confirms initialization with a `notifications/initialized` notification.
2. **`tools/list`**: the client receives the tool's name, description, schema and annotations. The model uses the description to decide when to call the tool.
3. **`tools/call`**: the client sends `{"name":"search_documents","arguments":{"query":"..."}}`. The method runs, and the matching chunks come back as text separated by `---`.

Annotations are hints telling the client how cautiously to treat the tool. The client cannot verify them and takes them on trust, so they must be truthful:

| Annotation | Value | Why |
| --- | --- | --- |
| `readOnlyHint` | `true` | only reads pgvector |
| `destructiveHint` | `false` | deletes or modifies nothing |
| `idempotentHint` | `true` | repeating a call with the same query changes nothing |
| `openWorldHint` | `false` | works only with our database, not the internet |

### Connecting Claude Code

The repository root contains `.mcp.json`, the project-scoped MCP config, kept in git:

```json
{ "mcpServers": { "document-pipeline": { "type": "http", "url": "http://localhost:8080/mcp" } } }
```

Claude Code reads it only from the directory it was started in, and only at startup. On first launch it asks whether to allow the project's server, which protects against untrusted configs in cloned repositories.

```bash
mvn spring-boot:run          # in one terminal
claude                       # in another, from the repo root
/mcp                         # document-pipeline should be connected, with search_documents inside
```

If the approval was declined at some point, reset it with `claude mcp reset-project-choices`.

Without a client, curl only:

```bash
curl -i -X POST http://localhost:8080/mcp -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl","version":"0"}}}'
# take Mcp-Session-Id from the response; per the protocol the client confirms initialization first:
curl -s -X POST http://localhost:8080/mcp -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -H 'Mcp-Session-Id: <id>' -d '{"jsonrpc":"2.0","method":"notifications/initialized"}'
curl -s -X POST http://localhost:8080/mcp -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -H 'Mcp-Session-Id: <id>' -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
```

### Known limitation: duplicates in the top-4

One email is stored several times: the email body, the PDF attachment and the receipt. For the query "invoice", all 4 results were chunks of the same receipt email, and the line with the largest charge made it into none of them. Possible fixes: fetch more candidates and keep 1–2 chunks per source, or use MMR (Maximal Marginal Relevance). Measure the effect with recall@k rather than by eye.

## Multi-agent pipeline: `/api/pipeline/run`

One uploaded invoice goes through three agents (Supervisor-Worker) and comes back as an analysis plus an email sent over SMTP (Mailpit locally, `http://localhost:8025`).

| Agent | Job |
| --- | --- |
| `IngestorAgent` | summarizes the parsed documents |
| `AnalystAgent` | extracts line items, stated total and amount due as JSON (`Analysis`), lists anomalies |
| `ArithmeticCheck` | plain code: sums line items, compares with the stated totals, finds duplicated lines. Its findings are prefixed `[verified by code]` |
| `EditorAgent` | reviews the analysis against the source (Reflection) and writes the email |
| `EmailNotifier` | sends the draft; a mail failure is logged and returned as `emailSent: false` |

"LLM extracts, code computes": the model only reads numbers off the document; every sum and comparison is done by `ArithmeticCheck`.

### State machine

`PipelineOrchestrator` does not call the agents in one long method. A run is a state object (`PipelineRun`), and each agent is a node (`Stage`):

```text
INGEST -> ANALYZE -> REVIEW -> WRITE_EMAIL -> NOTIFY -> COMPLETED
             ^          |
             +----------+  rejected and fewer than MAX_REVISIONS (2) re-analyses
any node throws -> FAILED (failedStage, error)
```

If the final Editor review is rejected after two re-analyses, the run fails at REVIEW and no notification is sent; the existing results remain available for inspection. The loop runs the current node until the stage is terminal. Every node writes its result into `PipelineRun` and returns the next stage, so all transitions are in one `switch`. A failing agent turns the run into `FAILED` with the node name and the reason, and everything filled in before it (`summary`, `analysis`) stays in the response instead of a bare 500. `reviews` keeps every Editor round, which shows why the Editor rejected on intermediate rounds.

### Runs in Postgres, started asynchronously

`POST /api/pipeline/run` answers `202 Accepted` at once, with `{"id": ...}` and a `Location: /api/pipeline/runs/{id}` header. The run itself goes to a private single-thread pool: one Ollama on an 8 GB machine serves one request at a time anyway. The queue holds 5 runs; when it is full, the request gets `503` instead of piling up in memory (backpressure). A private `ThreadPoolExecutor` is used instead of `@Async` because declaring an `Executor` bean would replace Spring Boot's shared `applicationTaskExecutor`.

After every node `PipelineRunRepository.save` upserts the whole `PipelineRun` into table `pipeline_run` (`stage` as a column for filtering, everything else as `jsonb`). `GET /api/pipeline/runs/{id}` returns the stored JSON, so progress is visible while the run is going and after a restart.

The documents are not stored (`@JsonIgnore`), so an interrupted run cannot be resumed. On startup, every run left in a non-terminal stage is marked `FAILED` with `failedStage` set to where it stopped and `error: "Interrupted by application restart"`.

The schema is managed by Flyway (`src/main/resources/db/migration`). The database already had Spring AI's tables, so `baseline-on-migrate=true` with `baseline-version=0` makes Flyway accept it without skipping `V1`.

```bash
ID=$(curl -s -F file=@src/test/resources/invoice-with-anomalies.eml localhost:8080/api/pipeline/run | jq -r .id)
while true; do curl -s localhost:8080/api/pipeline/runs/$ID | jq -c '{stage, reviews: (.reviews|length), error}'; sleep 20; done
psql -d llm_caller -c "select id, stage, updated_at - created_at as took from pipeline_run order by created_at;"
```

`PipelineOrchestratorTest` checks the transitions with Mockito stubs instead of agents, in under a second and without Ollama.

### Known limitations

- `qwen3.5:4b` still adds up line items in its own anomalies despite the prompt, so arithmetic findings appear twice: once from the model, once `[verified by code]`.
- The Editor can be wrong too: in one run it rejected a correct analysis, claiming the duplicated "Managed backups" line did not exist in the source.

## What's in the database

Database `llm_caller`, table `vector_store`. Spring AI creates it at startup (`spring.ai.vectorstore.pgvector.initialize-schema=true`). The vector dimension `768` must match the embedding model. Changing the model means changing `dimensions` and re-indexing every document.

```bash
psql -d llm_caller -c "select count(*) from vector_store;"
psql -d llm_caller -c "select id, left(content, 60), metadata->>'chunkIndex' as idx, vector_dims(embedding) from vector_store limit 5;"
```

## Checking by hand

```bash
ollama serve                 # or open the Ollama app
ollama list                  # nomic-embed-text and qwen3.5:4b should be listed
mvn spring-boot:run

# in another terminal:
curl -F 'file=@"src/test/resources/contoso-cloud-receipt.eml"' http://localhost:8080/api/documents/ingest
curl -i -F "file=@pom.xml" http://localhost:8080/api/documents/ingest
```

The second command should return 400.

Shell and curl pitfalls:

- In interactive zsh, `#` is **not** treated as a comment (neither at the end of a line nor at its start); it is passed to the command as an argument. The `#` comments in the blocks above are for reading; copy the commands without them.
- In `-F`, curl treats a comma in a file name as a separator between multiple files. Put names with commas or spaces in double quotes inside single quotes: `-F 'file=@"name, with comma.eml"'`.

## Differences from the vanilla version (tag `vanilla-java`)

The mechanics are the same as in the vanilla version. The differences:

| | Vanilla | Spring (`main`) |
| --- | --- | --- |
| Vector store | LangChain4j `InMemoryEmbeddingStore`, lost on restart | pgvector in Postgres, persistent |
| Embeddings | Ollama called by hand via LangChain4j | Spring AI `VectorStore` calls the `EmbeddingModel` itself |
| Entry point | CLI `RagChatbot` | REST endpoints |
| Tools over MCP | STDIO server (LangChain4j), started as a subprocess | Streamable HTTP server via `@McpTool` |
