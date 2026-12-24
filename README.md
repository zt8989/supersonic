[中文版](README_CN.md) | [日本語版](README_JP.md) | [Docs](https://supersonicbi.github.io/)

![Java CI](https://github.com/tencentmusic/supersonic/workflows/supersonic%20CI/badge.svg)

# SuperSonic

SuperSonic is the next-generation AI+BI platform that unifies **Chat BI** (powered by LLM) and **Headless BI** (powered by semantic layer) paradigms. This unification ensures that Chat BI has access to the same curated and governed semantic data models as traditional BI. Furthermore, the implementation of both paradigms benefit from each other:

- Chat BI's Text2SQL gets augmented with context-retrieval from semantic models.
- Headless BI's query interface gets extended with natural language API.

<img src="https://github.com/supersonicbi/supersonic-website/blob/main/static/img/supersonic_ideas.png" height="75%" width="75%" />

SuperSonic provides a **Chat BI interface** that empowers users to query data using natural language and visualize the results with suitable charts. To enable such experience, the only thing necessary is to build logical semantic models (definition of metric/dimension/tag, along with their meaning and relationships) through a **Headless BI interface**. Meanwhile, SuperSonic is designed to be extensible and composable, allowing custom implementations to be added and configured with Java SPI.

<img src="https://github.com/supersonicbi/supersonic-website/blob/main/static/img/supersonic_demo.gif" height="100%" width="100%" />

## Motivation

The emergence of Large Language Model (LLM) like ChatGPT is reshaping the way information is retrieved, leading to a new paradigm in the field of data analytics known as Chat BI. To implement Chat BI, both academia and industry are primarily focused on harnessing the power of LLMs to convert natural language into SQL, commonly referred to as Text2SQL or NL2SQL. While some approaches show promising results, their **reliability** falls short for large-scale real-world applications.

Meanwhile, another emerging paradigm called Headless BI, which focuses on constructing unified semantic data models, has garnered significant attention. Headless BI is implemented through a universal semantic layer that exposes consistent data semantics via an open API.

From our perspective, the integration of Chat BI and Headless BI has the potential to enhance the Text2SQL generation in two dimensions:

1. Incorporate data semantics (such as business terms, column values, etc.) into the prompt, enabling LLM to better understand the semantics and **reduce hallucination**.
2. Offload the generation of advanced SQL syntax (such as join, formula, etc.) from LLM to the semantic layer to **reduce complexity**. 

With these ideas in mind, we develop SuperSonic as a practical reference implementation and use it to power our real-world products. Additionally, to facilitate further development we decide to open source SuperSonic as an extensible framework.

## Out-of-the-box Features

- Built-in Chat BI interface for *business users* to enter natural language queries
- Built-in Headless BI interface for *analytics engineers* to build semantic data models
- Built-in rule-based semantic parser to improve efficiency in certain scenarios (e.g. demonstration, integration testing)
- Built-in support for input auto-completion, multi-turn conversation as well as post-query recommendation
- Built-in support for three-level data access control: dataset-level, column-level and row-level

## Extensible Components

The high-level architecture and main process flow is as follows:

<img src="https://github.com/supersonicbi/supersonic-website/blob/main/static/img/supersonic_components.png" height="65%" width="65%" /> 

- **Knowledge Base:** extracts schema information periodically from the semantic models and build dictionary and index to facilitate schema mapping.

- **Schema Mapper:** identifies references to schema elements(metrics/dimensions/entities/values) in user queries. It matches the query text against the knowledge base.

- **Semantic Parser:** understands user queries and generates semantic query statement. It consists of a combination of rule-based and LLM-based parsers, each of which deals with specific scenarios.

- **Semantic Corrector:** checks validity of semantic query statement and performs correction if necessary. It consists of a combination of rule-based and LLM-based correctors, each of which deals with specific scenarios.

- **Semantic Translator:** converts semantic query statement into SQL statement that can be executed against physical data models.

- **Chat Plugin:** extends functionality with third-party tools. Given a list of configured plugins with descriptions and sample questions, an LLM will be leveraged to select the most suitable one.

- **Chat Memory:** encapsulates a collection of historical query trajectories that can be recalled to facilitate few-shot prompting.

## Quick Demo

Configure a deployment-specific JWT signing secret before starting the application:

```bash
export SUPERSONIC_JWT_SECRET="$(openssl rand -hex 64)"
```

Generate it once, store it privately, and reuse the same value across restarts and instances.
The startup check rejects missing, malformed, short, or published default secrets.
Custom configurations can set `s2.authentication.token.appSecret` as `appKey:secret` mappings.

### Online playground
Visit http://117.72.46.148:9080 to register and experience as a new user. Please do not modify system configurations. We will restart to reset configurations regularly every weekend.

### Docker Deployment
- Install Docker and docker-compose.
- Download the docker-compose.yml file; Execute: wget https://raw.githubusercontent.com/tencentmusic/supersonic/master/docker/docker-compose.yml.
- Execute "docker-compose up -d".
- Open a browser and visit http://localhost:9080 to start exploring.

### Local build
SuperSonic comes with sample semantic models as well as chat conversations that can be used as a starting point. Please follow the steps: 

- Download the latest prebuilt binary from the [release page](https://github.com/tencentmusic/supersonic/releases)
- Run script "assembly/bin/supersonic-daemon.sh start" to start a standalone Java service
- Visit http://localhost:9080 in the browser to start exploration

### Database schema upgrade for existing deployments

If you upgrade an existing database volume (created by an older version) to the current code, the schema may drift from `launchers/standalone/src/main/resources/db/schema-postgres.sql` (e.g. missing columns or outdated indexes). For PostgreSQL:

- Run the migration script once: `psql -h <host> -U <user> -d <database> -f launchers/standalone/src/main/resources/config.update/sql-update-postgres.sql` (statements are idempotent).
- Optionally verify alignment first with `scripts/pg-schema-check.sh` (compares `schema-postgres.sql` against `information_schema` and prints difference list with ALTER suggestions).
- MySQL deployments keep using the existing `config.update/sql-update-mysql.sql`.

## LLM timeout and retries (intent parsing failure troubleshooting)

ChatBI intent parsing generates S2SQL with a large language model. When the LLM call itself fails (timeout, network, authentication, etc.), the parse returns a FAILED terminal state with the real reason (the frontend shows "intent parsing failed + reason" instead of spinning forever), and the terminal state is persisted to `s2_chat_query.parse_state` / `parse_error_msg` (run the `config.update/sql-update-*.sql` migration on existing databases).

Related knobs:

| Setting | Where | Default | Description |
|---|---|---|---|
| Timeout (seconds) | Model management → edit LLM (`ChatModelConfig.timeOut`) | 60 | Per-request HTTP timeout against the LLM |
| HTTP retries | `ChatModelConfig.maxRetries` (no UI field, stored in `s2_chat_model.config`) | 3 | langchain4j client retries per failed request (timeout / 5xx, etc.) |
| Parse recall rounds | `s2.recall.max.retries` (see `launchers/standalone/src/main/resources/s2-config.yaml`) | 3 | Extra rounds with higher temperature when the LLM answers with unusable SQL; a failed LLM call does not consume rounds |

Worst-case duration: when the LLM call fails, parsing lasts at most `timeOut × maxRetries` (streaming mode uses the idle-timeout semantics below; the formula applies to the sync fallback); when the LLM answers but the SQL is unusable, ≈ `timeOut × maxRetries × s2.recall.max.retries`. The frontend request timeout is 120s (chat-sdk `REQUEST_TIMEOUT_MS`); keep `timeOut × maxRetries` below it (e.g. timeOut=30, maxRetries=3 → 90s), otherwise the frontend times out first and shows a "parse request timeout" tip (still never spins forever).

## AG-UI event protocol and A2UI component catalog

Chat Q&A provides a **single orchestration stream endpoint**: `POST /api/chat/query/stream` (`text/event-stream`, idempotent via `runId`). The frontend sends only the question and context (`queryText`, `chatId`, `agentId`, `dataSetId`, `queryFilters`); **SQL never passes through the frontend** — the server drives all parsing stages, automatically executes the top-1 candidate after parsing (or the frontend starts a "switch candidate" run carrying only `parseId`), and converts execution results into A2UI render messages. Events follow the AG-UI envelope (SSE `event:` + JSON `data:`) and all carry `runId`, `timestamp`, `schemaVersion`. The previous custom `/api/chat/query/parse/stream` scheme (thinking_*/message_*) is retired without compatibility; REST `parse/execute/queryData` remain as fallback and for other callers.

Event catalog (server `AgUiEventType`):

```
event: RUN_STARTED        data: {"threadId": <chatId>}
event: TOOL_CALL_START    data: {"toolCallId":"...","toolCallName":"schema_mapping"}
event: TOOL_CALL_ARGS     data: {"toolCallId":"...","delta":"{...}","metadata":{...}}
event: TOOL_CALL_END      data: {"toolCallId":"..."}
event: STATE_SNAPSHOT     data: {"snapshot":{"queryId":100,"candidates":[{"parseId":1,"s2sql":"...","dataSet":"...","confidence":0.9}]}}
event: STATE_DELTA        data: {"deltaOps":[{"op":"add","path":"/finalSql","value":"..."},{"op":"add","path":"/queryId","value":100},{"op":"add","path":"/executeState","value":"SUCCESS"}]}
event: TOOL_CALL_RESULT   data: {"content":{"queryId":100,"rowCount":10,"columns":[{"name":"Department","type":"varchar","bizName":"department"}]}}
event: CUSTOM             data: {"name":"a2ui","value":{...A2UI message...}}
event: RUN_FINISHED       data: {}
event: RUN_ERROR          data: {"code":"llm_call_failed","message":"real reason"}
```

Stage names are fixed: `schema_mapping` / `intent_parse` / `sql_generate` / `sql_correct` / `sql_translate` / `sql_execute`; ARGS `metadata` carries candidate S2SQL fragments, correction/translation results. LLM text output uses AG-UI `TEXT_MESSAGE_*` (reserved, not produced today).

Happy-path order: `RUN_STARTED → TOOL_CALL_* (schema_mapping → intent_parse → sql_generate → sql_correct → sql_translate) → STATE_SNAPSHOT → TOOL_CALL_*(sql_execute) → TOOL_CALL_RESULT → STATE_DELTA → CUSTOM(a2ui)* → RUN_FINISHED`; any failure lands `RUN_ERROR` (real code/message) as the terminal event.

**Keep-alive and idle timeout**: the server emits an SSE comment line every 15s; the frontend resets its idle countdown (default 30s, chat-sdk `AG_UI_STREAM_IDLE_TIMEOUT_MS`) on any byte and does NOT fall back on idle timeout (avoiding duplicate parsing); on stream unavailability (HTTP errors) or `RUN_ERROR` the frontend falls back to REST.

**A2UI component catalog** (CUSTOM events with `name: "a2ui"`, `value.action = surface.create | component.create`; the catalog is restricted and no arbitrary HTML is rendered; mapping is centralized in chat-sdk `A2uiRenderer`):

| Component | Fields | Purpose |
|---|---|---|
| `chart` | `queryId`, `chartType` (recommended bar/pie/line/table), `columns`, `data` | chart |
| `table` | `queryId`, `columns`, `data` | data table |
| `text` / `markdown` | `content` | text / Markdown summary |
| `metric_card` | `title`, `value`, `queryId` | single metric card |
| `candidate_selector` | `candidates` (parseId/S2SQL/dataset) | candidate switch; click starts a "switch candidate" run (parseId only) |

## How to build and deploy

## Build and Development

Please refer to project [Docs](https://supersonicbi.github.io/docs/%E7%B3%BB%E7%BB%9F%E9%83%A8%E7%BD%B2/%E6%BA%90%E7%A0%81%E7%BC%96%E8%AF%91%E9%83%A8%E7%BD%B2/). 

## WeChat Contact

Please follow SuperSonic wechat official account:

<img src="https://github.com/supersonicbi/supersonic-website/blob/main/static/img/supersonic_wechat_oa.png" height="50%" width="50%" />
