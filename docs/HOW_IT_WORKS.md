# How it works

Как устроен RAG в Spring-версии (`main`): зачем загружать документы, зачем при этом нужна Ollama и что лежит в базе.

## Идея: RAG в двух фазах

LLM ничего не знает про наши письма и PDF. Отдавать ей все документы целиком в каждом запросе нельзя: контекстное окно ограничено, а запрос получится медленным и дорогим. Поэтому работа делится на две фазы:

| Фаза | Когда | Что происходит |
| --- | --- | --- |
| **Индексация** (`POST /api/documents/ingest`) | один раз на документ | документ режется на чанки → для каждого чанка считается эмбеддинг → чанк вместе с вектором сохраняется в pgvector |
| **Вопрос** (`POST /api/chat`) | на каждый вопрос | для вопроса считается эмбеддинг → pgvector находит top-K ближайших чанков → чат-модель получает вопрос и эти чанки, отвечает по ним |

Дорогая работа (векторы для всех документов) делается заранее и сохраняется. Во время вопроса считается только один вектор и выполняется быстрый поиск по индексу.

## Две модели Ollama, у каждой своя задача

```properties
spring.ai.ollama.chat.options.model=qwen3.5:4b             # генерирует ответы (фаза «вопрос»)
spring.ai.ollama.embedding.options.model=nomic-embed-text  # превращает текст в вектор (обе фазы)
```

- **`nomic-embed-text`** — модель эмбеддингов, ~274 MB. Ничего не генерирует. Превращает текст в вектор из 768 чисел. У текстов с близким смыслом векторы близки, даже если слова разные: «сколько я заплатил» окажется рядом с «Amount paid: $5.00».
- **`qwen3.5:4b`** — чат-модель. Нужна только при ответе на вопрос. Начинали с `llama3.2:1b`, но 1B-модель отказывалась отвечать («I can't answer»), хотя нужные чанки были в контексте. 4B-модель отвечает правильно, но медленнее.

**Поэтому при загрузке документов Ollama должна быть запущена.** `vectorStore.add(...)` сам вызывает модель эмбеддингов для каждого чанка. Если Ollama не запущена, `/ingest` вернёт 500, а в логе будет `Connection refused` на `localhost:11434`.

## Конвейер загрузки

```text
.eml / .pdf  (multipart upload)
   │  DocumentController            POST /api/documents/ingest; 400, если тип файла не поддерживается
   ▼
IngestionService                    выбирает парсер по расширению файла
   │  EmailDocumentParser           тело письма + вложения (.pdf, .xlsx) → по DocumentRecord на каждое
   │  PdfDocumentParser             весь текст PDF → один DocumentRecord
   ▼
TextChunker                         куски по 500 символов с перекрытием 50
   ▼
DocumentIndex → VectorStore.add()   эмбеддинг каждого чанка через nomic-embed-text
   ▼
Postgres, таблица vector_store      id, content, metadata (jsonb), embedding vector(768)
```

Эндпоинт возвращает число чанков. Пример: письмо с квитанцией Contoso Cloud (тело + 2 PDF) даёт 17 чанков.

### Зачем перекрытие при нарезке

Предложение, которое попало на границу двух чанков, целиком окажется хотя бы в одном из них. Поиск не потеряет смысл на стыке.

### Почему повторная загрузка не создаёт дубли

ID чанка не случайный. Это UUID, вычисленный из `sourceName | title | chunkIndex` (`UUID.nameUUIDFromBytes`). Тот же файл даёт те же ID, и pgvector перезаписывает строки (upsert) вместо добавления новых. Проверка: загрузите файл дважды, `count(*)` не изменится.

## Фаза вопроса: `/api/chat`

`ChatService` собирает `ChatClient` с тремя advisor'ами. Advisor — это перехватчик вокруг каждого запроса к модели:

- **`MessageChatMemoryAdvisor`** отвечает за память диалога. Перед вызовом модели подставляет историю диалога по `conversationId`, после вызова сохраняет новую пару вопрос/ответ. История хранится в Postgres, в таблице `spring_ai_chat_memory` (стартер `spring-ai-starter-model-chat-memory-repository-jdbc`). Поэтому она переживает перезапуск, а в промпт попадают последние 20 сообщений.
- **`QuestionAnswerAdvisor`** делает RAG. Считает эмбеддинг вопроса, берёт из pgvector top-4 чанка и дописывает их в промпт. Шаблон промпта свой (`RAG_TEMPLATE`), потому что стандартный велит отказываться, если ответа нет в документах. Из-за этого модель не отвечала на вопросы о самом диалоге («что я спрашивал первым?»).
- **`SimpleLoggerAdvisor`** пишет в лог полный запрос к модели (с подставленным контекстом) и ответ. Работает, только если включён DEBUG: `logging.level.org.springframework.ai.chat.client.advisor=DEBUG`.

```bash
curl -s -X POST http://localhost:8080/api/chat -H 'Content-Type: application/json' -d '{"message":"How much did I pay Contoso Cloud and what is the receipt number?"}'
```

### Диалог и стриминг

`conversationId` выдаёт сервер. В первом запросе его не передают, в ответе он приходит. Дальше клиент отправляет его обратно с каждым запросом.

```bash
# обычный ответ: JSON {"conversationId": "...", "answer": "..."}
curl -s -X POST http://localhost:8080/api/chat -H 'Content-Type: application/json' -d '{"message":"How much did I pay Contoso Cloud?"}'
curl -s -X POST http://localhost:8080/api/chat -H 'Content-Type: application/json' -d '{"conversationId":"<id>","message":"What was the first question I asked you?"}'

# стриминг (SSE): id приходит в заголовке X-Conversation-Id, токены — строками data:{"text":"..."}
curl -N -i -X POST http://localhost:8080/api/chat/stream -H 'Content-Type: application/json' -d '{"message":"How much did I pay Contoso Cloud?"}'
```

Почему куски стрима обёрнуты в JSON: по стандарту SSE клиент удаляет один пробел после `data:`. Пробелы между словами модель присылает в начале токена (`" on"`), и без JSON браузер склеил бы слова.

Если модель однажды ответила «не могу», этот ответ остаётся в истории, и дальше модель его повторяет. Такой диалог проще начать заново, без `conversationId`.

### Модель `qwen3.5:4b`: режим рассуждений выключен

`spring.ai.ollama.chat.think=false`. По умолчанию qwen сначала долго «думает». Контекстное окно Ollama — 4096 токенов, и рассуждения съедали его целиком: ответ приходил пустым (`"answer":""`).

### Как разбирать плохой ответ

Найдите в логе приложения `SimpleLoggerAdvisor` и посмотрите на строку `request:`. В `qa_retrieved_documents` видно, какие чанки нашлись и с каким `score`.

- **Нужных чанков в контексте нет** — проблема в поиске: нарезка, модель эмбеддингов, top-K.
- **Нужные чанки есть, а ответ неверный** — проблема в чат-модели. Её меняют одной строкой в properties.

## MCP-сервер: `/mcp`

Поиск по документам доступен не только через REST, но и как MCP-инструмент. Любой MCP-клиент (Claude Code, Claude Desktop, IDE) может его найти и вызвать без кода на нашей стороне. Стартер `spring-ai-starter-mcp-server-webmvc` поднимает эндпоинт `POST /mcp` (транспорт Streamable HTTP, `spring.ai.mcp.server.protocol=STREAMABLE`).

`DocumentSearchTool` — обычный Spring bean. Метод с `@McpTool` становится инструментом `search_documents`, контроллер не нужен. JSON-схему входа Spring AI строит из сигнатуры: `@McpToolParam String query` превращается в `{"query": string, required}`. Внутри вызывается тот же `DocumentIndex.search(query, 4)`, что и в RAG чата.

Как проходит вызов (JSON-RPC 2.0):

1. **`initialize`** — клиент и сервер договариваются о версии протокола. Сервер возвращает заголовок `Mcp-Session-Id`, клиент передаёт его во всех следующих запросах и подтверждает инициализацию уведомлением `notifications/initialized`.
2. **`tools/list`** — клиент получает имя, описание, схему и аннотации инструмента. По описанию модель решает, когда инструмент вызывать.
3. **`tools/call`** — клиент передаёт `{"name":"search_documents","arguments":{"query":"..."}}`. Метод выполняется, найденные чанки возвращаются текстом через `---`.

Аннотации — подсказки для клиента, насколько осторожно обращаться с инструментом. Проверить их клиент не может и верит на слово, поэтому они должны соответствовать правде:

| Аннотация | Значение | Почему так |
| --- | --- | --- |
| `readOnlyHint` | `true` | только читает pgvector |
| `destructiveHint` | `false` | ничего не удаляет и не меняет |
| `idempotentHint` | `true` | повторный вызов с тем же запросом ничего не меняет |
| `openWorldHint` | `false` | работает только с нашей базой, не с интернетом |

### Подключение Claude Code

В корне репозитория лежит `.mcp.json`. Это MCP-конфиг проекта, он хранится в git:

```json
{ "mcpServers": { "llm-caller": { "type": "http", "url": "http://localhost:8080/mcp" } } }
```

Claude Code читает его только из папки, где запущен, и только при старте. При первом запуске он спрашивает, разрешить ли сервер из проекта. Это защита от чужих конфигов в склонированных репозиториях.

```bash
mvn spring-boot:run          # в одном терминале
claude                       # в другом, из корня репо
/mcp                         # llm-caller должен быть connected, внутри search_documents
```

Если разрешение когда-то отклонили, сбросить его: `claude mcp reset-project-choices`.

Без клиента, только curl:

```bash
curl -i -X POST http://localhost:8080/mcp -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl","version":"0"}}}'
# взять Mcp-Session-Id из ответа; по протоколу клиент сначала подтверждает инициализацию:
curl -s -X POST http://localhost:8080/mcp -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -H 'Mcp-Session-Id: <id>' -d '{"jsonrpc":"2.0","method":"notifications/initialized"}'
curl -s -X POST http://localhost:8080/mcp -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -H 'Mcp-Session-Id: <id>' -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
```

### Известное ограничение: дубли в top-4

Одно письмо лежит в базе несколько раз: тело письма, PDF-вложение и квитанция. На запрос «invoice» все 4 результата оказались кусками одного счёта Contoso Cloud, и строка с самой крупной позицией не попала ни в один. Возможные исправления: брать больше кандидатов и оставлять 1–2 чанка на источник, или MMR (Maximal Marginal Relevance). Эффект стоит мерить recall@k, а не на глаз.

## Что лежит в базе

База `llm_caller`, таблица `vector_store`. Её создаёт Spring AI при старте (`spring.ai.vectorstore.pgvector.initialize-schema=true`). Размерность вектора `768` должна совпадать с моделью эмбеддингов. Если сменить модель, нужно изменить `dimensions` и переиндексировать все документы.

```bash
psql -d llm_caller -c "select count(*) from vector_store;"
psql -d llm_caller -c "select id, left(content, 60), metadata->>'chunkIndex' as idx, vector_dims(embedding) from vector_store limit 5;"
```

## Как проверить руками

```bash
ollama serve                 # или открыть приложение Ollama
ollama list                  # должны быть nomic-embed-text и qwen3.5:4b
mvn spring-boot:run

# в другом терминале:
curl -F 'file=@"src/test/resources/contoso-cloud-receipt.eml"' http://localhost:8080/api/documents/ingest
curl -i -F "file=@pom.xml" http://localhost:8080/api/documents/ingest
```

Вторая команда должна вернуть 400.

Подводные камни shell и curl:

- В интерактивном zsh `#` в конце строки **не** считается комментарием, а уходит в команду как аргумент.
- В `-F` curl считает запятую в имени файла разделителем нескольких файлов. Имя с запятой или пробелами берите в двойные кавычки внутри одинарных: `-F 'file=@"name, with comma.eml"'`.

## Отличие от vanilla-версии (тег `vanilla-java`)

Механика та же, что в Vanilla-версии. Отличия:

| | Vanilla | Spring (`main`) |
| --- | --- | --- |
| Хранилище векторов | LangChain4j `InMemoryEmbeddingStore`, пропадает при перезапуске | pgvector в Postgres, хранится постоянно |
| Эмбеддинги | вызов Ollama вручную через LangChain4j | Spring AI `VectorStore` вызывает `EmbeddingModel` сам |
| Вход | CLI `RagChatbot` | REST-эндпоинты |
