# llm-caller

Учебный проект по Java AI Roadmap: RAG-чатбот, парсеры документов (Excel / Email / PDF), MCP-сервер.
Существует в двух версиях, обе живут в одном git-репозитории.

| Версия | Где лежит | Что внутри |
| --- | --- | --- |
| **Vanilla** (без фреймворков) | тег `vanilla-java` | `DocumentIndex` на LangChain4j + `InMemoryEmbeddingStore`, `RagChatbot` (CLI), STDIO MCP-сервер, всё создаётся через `new` |
| **Spring** (актуальная) | ветка `main` | Spring Boot + Spring AI, бины, `VectorStore` (pgvector), REST, MCP через `@McpTool` |

Как всё устроено внутри: зачем загружать документы, зачем при загрузке нужна Ollama, что лежит в pgvector. См. [docs/HOW_IT_WORKS.md](docs/HOW_IT_WORKS.md).

## Переключение между версиями

Перед любым переключением рабочее дерево должно быть чистым:

```bash
git status --short          # пусто = можно переключаться
```

Если есть незакоммиченные изменения — либо `git commit`, либо `git stash` (вернуть: `git stash pop`).

### Посмотреть Vanilla-версию

```bash
git switch --detach vanilla-java    # рабочее дерево = состояние тега (read-only просмотр)
mvn clean test                      # собрать и проверить
```

### Вернуться к Spring-версии

```bash
git switch main
```

### Обе версии одновременно, в двух папках

Удобно, чтобы сравнивать код в IDE, ничего не переключая:

```bash
git worktree add ../llm-caller-vanilla vanilla-java   # создать вторую папку с vanilla-версией
git worktree list                                     # показать все рабочие папки
git worktree remove ../llm-caller-vanilla             # убрать, когда не нужна (коммиты не теряются)
```

### Взять один файл из другой версии, ничего не переключая

```bash
git show vanilla-java:src/main/java/com/example/DocumentIndex.java    # вывести в терминал
git restore --source=vanilla-java -- src/main/java/com/example/RagChatbot.java   # положить в текущее дерево
```

### Сравнить версии

```bash
git diff vanilla-java --stat                                # список изменённых файлов
git diff vanilla-java -- src/main/java/com/example/DocumentIndex.java   # один файл
```

## Если хочется поправить Vanilla-версию

`git switch --detach` — режим просмотра: коммиты, сделанные в нём, легко потерять. Для правок заведите ветку:

```bash
git switch -c vanilla-fixes vanilla-java
```

## Запуск

```bash
mvn clean test                # тесты
mvn spring-boot:run           # Spring-версия (нужен Postgres + Ollama, см. application.properties)
```
