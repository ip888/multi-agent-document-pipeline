# llm-caller

A learning project following the Java AI Roadmap: a RAG chatbot, document parsers (Excel / Email / PDF), and an MCP server.
It exists in two versions, both living in the same git repository.

| Version | Where | What's inside |
| --- | --- | --- |
| **Vanilla** (no frameworks) | tag `vanilla-java` | `DocumentIndex` on LangChain4j + `InMemoryEmbeddingStore`, `RagChatbot` (CLI), STDIO MCP server, everything wired with `new` |
| **Spring** (current) | branch `main` | Spring Boot + Spring AI, beans, `VectorStore` (pgvector), REST, MCP via `@McpTool` |

How it all works inside (why documents are ingested, why Ollama is needed for ingestion, what's stored in pgvector, how the MCP server is called): see [docs/HOW_IT_WORKS.md](docs/HOW_IT_WORKS.md).

## Switching between versions

The working tree must be clean before any switch:

```bash
git status --short          # empty = safe to switch
```

If there are uncommitted changes, either `git commit` or `git stash` them (restore with `git stash pop`).

### View the vanilla version

```bash
git switch --detach vanilla-java    # working tree = the tag's state (read-only browsing)
mvn clean test                      # build and verify
```

### Back to the Spring version

```bash
git switch main
```

### Both versions at once, in two directories

Handy for comparing code in the IDE without switching anything:

```bash
git worktree add ../llm-caller-vanilla vanilla-java   # create a second directory with the vanilla version
git worktree list                                     # list all working directories
git worktree remove ../llm-caller-vanilla             # remove it when no longer needed (no commits are lost)
```

### Take a single file from the other version without switching

```bash
git show vanilla-java:src/main/java/com/example/DocumentIndex.java    # print to the terminal
git restore --source=vanilla-java -- src/main/java/com/example/RagChatbot.java   # put it into the current tree
```

### Compare versions

```bash
git diff vanilla-java --stat                                # list of changed files
git diff vanilla-java -- src/main/java/com/example/DocumentIndex.java   # a single file
```

## Making changes to the vanilla version

`git switch --detach` is a browsing mode: commits made in it are easy to lose. Create a branch for changes:

```bash
git switch -c vanilla-fixes vanilla-java
```

## Running

```bash
mvn clean test                # tests
mvn spring-boot:run           # Spring version (needs Postgres + Ollama, see application.properties)
claude                        # Claude Code from the repo root picks up the MCP server from .mcp.json
```
