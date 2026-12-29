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

### Docker images: separated frontend / backend build and runtime

The two production images are built and run independently (frontend static files are served by an nginx image that also reverse-proxies API calls to the backend image; the backend image no longer bundles any frontend assets):

```bash
# Build the backend image only (default tag docker.io/library/supersonic-standalone:local)
podman compose --env-file docker/build.env -f docker/docker-compose.build.yml build supersonic-standalone
# Build the frontend image only (default tag docker.io/library/supersonic-webapp:local)
podman compose --env-file docker/build.env -f docker/docker-compose.build.yml build supersonic-webapp
# Or build both at once: drop the service name; on standard Docker platforms use docker compose (equivalent)

# Equivalent direct build commands (see each Dockerfile header for details):
podman build --layers -t docker.io/library/supersonic-standalone:local -f docker/Dockerfile.standalone .
podman build --layers -t docker.io/library/supersonic-webapp:local     -f docker/Dockerfile.webapp .
```

- Registry/mirror ARGs default to official sources; China values are injected via `docker/build.env` (public mirror URLs only, no secrets). podman-compose 1.6.0 has a known quirk (it concatenates the `build.dockerfile` relative path onto the build context a second time); with podman, fall back to the direct build commands above.
- The full image is layered-cache based (fe-deps/be-deps depend only on manifests; changing source code does not re-download dependencies). Changing any module only rebuilds its own and downstream layers.

To deploy the two images (PG + backend + frontend nginx, with nginx as the only entry point and the backend not exposing host ports), see `docker/deploy/README.md`.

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

## AG-UI event protocol and A2UI rendering (official SDKs)

Chat Q&A provides a **single orchestration stream endpoint**: `POST /api/chat/query/stream` (`text/event-stream`, idempotent via `runId`). Both sides use the **official AG-UI SDKs**: the backend produces typed events with the AG-UI community Java SDK (`com.agui.community:java-core/java-server` 0.1.1, serializer aligned byte-for-byte with `@ag-ui/encoder`), and the frontend consumes the stream with `@ag-ui/client` (HttpAgent) + `@ag-ui/core` types. App-specific parameters ride in the standard `RunAgentInput.forwardedProps` (`queryText`, `chatId`, `agentId`, `dataSetId`, `queryFilters`, or `queryId`+`parseId` for a "switch candidate" run, plus `queryId`+`parseId` with `dateInfo`/`dimensionFilters`/`editedStatement` for an in-place "requery" run). **SQL never passes through the frontend** — the server drives all parsing stages and automatically executes the top-1 candidate. The chat UI is **stream-only**: there is no synchronous REST fallback in the webapp (REST `parse/execute/queryData` endpoints remain for MCP/openapi and other callers). The previous custom `/api/chat/query/parse/stream` scheme is retired without compatibility.

Event catalog (official AG-UI typed events, `com.agui.community.core.event.*` / `@ag-ui/core`):

```
data: {"type":"RUN_STARTED","threadId":"1","runId":"..."}
data: {"type":"TOOL_CALL_START","toolCallId":"...","toolCallName":"schema_mapping"}
data: {"type":"TOOL_CALL_ARGS","toolCallId":"...","delta":"{...}"}
data: {"type":"TOOL_CALL_END","toolCallId":"..."}
data: {"type":"STATE_SNAPSHOT","snapshot":{"queryId":100,"candidates":[...],"parseInfo":{...}}}
data: {"type":"TOOL_CALL_RESULT","toolCallId":"sql_execute","content":"{\"queryId\":100,...}"}
data: {"type":"STATE_DELTA","delta":[{"op":"add","path":"/finalSql","value":"SELECT ..."}]}
data: {"type":"CUSTOM","name":"a2ui","value":{...A2UI v1.0 message...}}
data: {"type":"RUN_FINISHED","threadId":"1","runId":"..."}
data: {"type":"RUN_ERROR","code":"llm_call_failed","message":"real reason"}
```

Stage names are fixed: `schema_mapping` / `intent_parse` / `sql_generate` / `sql_correct` / `sql_translate` / `sql_execute`. Happy path: `RUN_STARTED → TOOL_CALL_* (5 parse stages) → STATE_SNAPSHOT → TOOL_CALL_*(sql_execute) → TOOL_CALL_RESULT → STATE_DELTA → CUSTOM(a2ui)* → RUN_FINISHED`; any failure lands `RUN_ERROR` (real code/message) as the terminal event. Conformance: e2e decodes the real SSE stream with `parseSSEStream` + `verifyEvents` from `@ag-ui/client`, and a Java integration test uses `java-client`'s `HttpAgent` (see `ChatStreamAgUiConformanceIT`, enabled with `-Dagui.it.url=`).

**Keep-alive and idle timeout**: the server emits an SSE comment line every 15s; the frontend resets its idle countdown (default 30s, chat-sdk `AG_UI_STREAM_IDLE_TIMEOUT_MS`) on any byte and does NOT fall back on idle timeout (avoiding duplicate parsing); on stream unavailability or `RUN_ERROR` the frontend falls back to REST.

### A2UI message contract (official v1.0 protocol)

A2UI messages are sent as AG-UI `CUSTOM` events with `name: "a2ui"`, each `value` being an official **A2UI v1.0 wire message** (`{"version":"1.0", ...}`), validated in e2e against the official JSON schemas vendored at `scripts/e2e/e2e/support/a2ui-schemas/`:

1. `createSurface` — `surfaceId: "chat_<queryId>"`, `catalogId: "supersonic:chat"`;
2. `updateDataModel` — all data lives in the surface dataModel (`path: "/"`): `queryId`, `queryText`, `chartType`, `columns`, `rows`, `textSummary`, `metric`, `candidates`, `parseInfo` (`dataSet` / `queryMode` / `metrics` / `dimensions` / `dateInfo` / `schemaMap` / `fewShots` / `parsedS2SQL` / `correctedS2SQL` / `finalSql`), `thinking` (`status` / `text` / `costMs`, from the LLM `thought` output), `queryCostMs`, `parseError` / `resultError` (real failure reasons);
3. `updateComponents` — flat component list with mandatory `root` (`Column`); components reference data via `{"@path": "/..."}` bindings (surfaceId / component ids are stable, so future `updateComponents` / `updateDataModel` can refresh a surface in place).

**Result card layout (v3 workflow)**: instead of one flat tab group, the card is a workflow of three node cards rendered in arrival order as AG-UI events stream in — **思考过程 (top, ThinkingProcess; streams LLM reasoning, collapses to “已完成（N 字，耗时）”) → 意图解析 (chips: 数据集/查询模式/指标/下钻维度 + date filter row + 召回信息 tab) → SQL生成 (collapsed by default; tabs Schema映射 / Few-shot示例 / LLM解析S2SQL / 修正S2SQL / 最终执行SQL; header actions LLM解析S2SQL / 导出日志) → 数据查询 (chart/table switch, chart-type dropdown; single-value results render only a MetricCard; errors show the real reason with a retry button)**. History cards are rebuilt with the same deterministic message sequence (`rebuildA2uiMessages`).

**Component mapping table** (catalog `supersonic:chat`, derived from the official v1.0 basic catalog; implementations in chat-sdk `A2uiRenderer/supersonicCatalog.tsx`):

| A2UI component | Kind | Content |
|---|---|---|
| `Tabs` / `Column` / `Text` | standard basic-catalog | layout; Text renders markdown via project `MarkDown` (Text is used for plain-text conclusions) |
| `WorkflowNode` | extension | workflow node card: icon + title + 耗时, collapsible body, header actions (`tab:*` expands, custom actions go to `WorkflowActionsContext`), optional `errorText` red banner |
| `ThinkingProcess` | extension | top thinking-process block (light-yellow background + 3px light-orange left rule, no border): streams `TOOL_CALL_ARGS` increments while running, collapses to “已完成（N 字，耗时）” when done; data bound to `/thinking/*` |
| `IntentSummary` | extension | intent chips: 数据集 / 查询模式 / 指标 / 下钻维度 |
| `QueryFilterRow` | extension | date-range filter + 重新查询 (via `WorkflowActionsContext.onRequery`) |
| `SchemaMap` | extension | schema-mapping table: 类型 / 名称 / bizName / 来源 |
| `FewShotList` | extension | few-shot examples (question + SQL) |
| `ResultView` | extension | result area aligned with prototype v6: the 图表/表格 switch lives in the 数据查询 node header (chart default, gray card with question + 近7/30/60/90天 shortcuts with active highlight + chart-type dropdown line/bar/pie top-right of the chart view); table view keeps question title + table + 导出数据/导出图片; `errorText` renders the real error + 再试一次 and disables exports |
| `MetricCard` | extension | single-metric card (single-value results: 1 row × 1 numeric metric, no dimension column) |
| `RecallInfo` | extension | recalled metrics/dimensions (召回信息 tab) |
| `SqlView` | extension | SQL views; `editable: true` on 修正S2SQL adds an edit box + 重新执行 (REST execute, as before); all SQL tabs have copy |
| `CandidateSelector` | extension | candidate switch; click starts a "switch candidate" run (parseId only) |

The result card is the **v3 workflow layout** described above (思考过程 → 意图解析 → SQL生成 → 数据查询), so chart+table are a switch inside 数据查询 instead of stacking. Rendering is done by the official `@a2ui/react` (`A2uiSurface` + `MessageProcessor`); there is no hand-rolled A2UI parser.

## Chat session tree data model (issue #75)

Chat persistence keeps an **append-only session tree** alongside the legacy tables (`s2_chat_query` / `s2_chat_parse` keep being written as before; `/history/get` and friends are unchanged). Nodes are never `UPDATE`d or `DELETE`d — every change is "append new nodes + move the leaf pointer". Same-parent-multiple-children is a branch: switching candidates, correcting S2SQL, or retrying after an error grows a new branch instead of discarding history.

```sql
CREATE TABLE IF NOT EXISTS s2_chat_node (
  id          varchar(40) PRIMARY KEY,
  chat_id     bigint      NOT NULL,
  run_id      varchar(64),
  parent_id   varchar(40),
  seq         bigint      NOT NULL,          -- UNIQUE(chat_id, seq), allocated as node_count+1 under FOR UPDATE
  type        varchar(32) NOT NULL,          -- session|message|custom|model_change|thinking_level_change|context_edit
  payload     jsonb        NOT NULL,         -- H2 TEXT / MySQL JSON on the other dialects
  created_at  timestamp   NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_by  varchar(64)
);
CREATE TABLE IF NOT EXISTS s2_chat_tree (
  chat_id     bigint PRIMARY KEY,
  agent_id    bigint,
  leaf_id     varchar(40),                   -- active chain = leaf → session root backtrack
  node_count  bigint NOT NULL DEFAULT 0,
  updated_at  timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
);
```

Node payloads (full DDL in `launchers/standalone/src/main/resources/db/schema-*.sql`, upgrade scripts in `config.update/sql-update-*.sql`):

- `session` — root, one per chat: `{version, chatId, agentId, title, createdBy}`.
- `message` — `system` (full prompt text + `hash`; appended only when the hash changes vs the latest system node on the active chain — agent config / dataset binding / tool set all feed the hash; unchanged runs carry `promptRef` to it), `user` (two text blocks: the question plus a `<system-reminder>` block carrying dynamic recall — the frontend renders only the first block), `assistant` (one per LLM call: thinking/text/toolCall blocks + `meta` with provider/model/token usage from `ChatResponse.tokenUsage()`; unavailable fields are omitted, never fabricated; streaming tokens are SSE-only and the finished message is persisted whole), `toolResult` (`{toolCallId, name, status, output, costMs}`).
- `custom` — `run` (started/finished/error with real `error.code/message/stage`, `promptRef`, `promptHash`), `state` (candidate-id snapshot), `candidate` (render subset + `parseId` referencing the legacy parse rows), `a2ui` (op + v1.0 envelope body, replayed for deterministic rebuild), `ui-action` (`switch_candidate` / `correct_sql` / `retry` / `feedback` — the fork trigger: parent = current leaf, then leaf moves and a new run grows), `summary` / `context_edit` (type constants only, reserved).
- `model_change` / `thinking_level_change` — appended when the agent's model or thinking level changes vs the latest run.

Behavior: the write path hooks the stream orchestrator (`SessionTreeRecorder`) behind `chat.session.tree.enabled` (default `true`); recorder failures never break the stream. History rebuild reads the latest run segment of a queryId from the active chain and replays its `a2ui` nodes; chats without tree nodes fall back to the previous table-driven rebuild. REST: `GET /api/chat/session/{chatId}/tree` (fork points + branch summaries) and `POST /api/chat/session/{chatId}/leaf` (`{nodeId}`; server-side capability only — candidate timeline/switch UI comes later; rewinding to any historical node is allowed and old branches are kept). LLM context restore (active-chain message sequence) is a server-side service method for audit/replay, not exposed via REST. Known trade-offs: self-consistency multi-call token usage is persisted once (first call as representative); dataset-internal schema changes do not rotate the system hash until they change the agent's dataset binding.

## One-click Testing (worktree test workflow)

The repo ships an environment-agnostic one-click test entry: `scripts/test-all.sh` (Windows/cmd: `scripts\test-all.cmd`). Paths, ports and secrets are injected via arguments/environment variables only — nothing machine-specific is hardcoded; missing tools fail with explicit instructions instead of silently.

### Worktree readiness (Orca setup hook)

A newly created Orca worktree is test-ready automatically: repo-root `orca.yaml` wires `scripts.setup` to `scripts/orca/setup-worktree.sh` (parameters in `scripts/orca/worktree-setup.conf`, machine overrides in the gitignored `scripts/orca/setup.local.conf`; see `scripts/orca/README.md`). The hook copies missing gitignored env files, derives per-worktree ports/db/compose project (never touching the host 9080 stack), installs webapp + `scripts/e2e` dependencies and checks the backend toolchain. It is the **single** setup/dependency-install entry — there is no second `worktree-setup` script; `scripts/test-all.sh prepare` simply delegates to the same hook, and the test commands reuse the `node_modules` it installed (they only install when dependencies are missing, or with an explicit `--install`).

| Command | Coverage | Notes |
| --- | --- | --- |
| `scripts/test-all.sh check` | dependency precheck | checks java/maven/node/pnpm/container engine only |
| `scripts/test-all.sh prepare` | environment preparation | delegates to `scripts/orca/setup-worktree.sh` (the Orca hook); falls back to precheck + webapp install only when the hook is absent |
| `scripts/test-all.sh backend` | backend unit tests | `mvn test` on all modules; `--modules common,chat` limits to modules (+ upstream `-am`, `--exact` to disable); args after `--` pass through to mvn |
| `scripts/test-all.sh frontend` | frontend jest + tsc + build | supersonic-chat-sdk: jest (single CI run) + tsc; supersonic-fe: tsc + build:os-local + verify-bundle; `--install/--skip-install/--skip-jest/--skip-tsc/--skip-build` |
| `scripts/test-all.sh all` | backend + frontend | excludes e2e |
| `scripts/test-all.sh e2e-prepare` | e2e environment | container engine precheck, `scripts/e2e` npm deps, `.env.e2e` bootstrap, playwright chromium |
| `scripts/test-all.sh e2e-up` / `e2e-down [--purge]` / `e2e-status` | e2e container stack one-click up/down | isolated compose project: host ports default to the hook-derived `.env.e2e` / `docker/deploy/.env` values (19080 / 25432 if absent) — **never host port 9080**; isolated database (`supersonic_e2e`, dedicated volume) and auto-generated secrets (`scripts/e2e/e2e-stack.env`, gitignored) |
| `scripts/test-all.sh e2e` | full e2e | prepare + stack up + playwright run; **owner rule: coding workers must not execute e2e** — run by the dedicated acceptance assistant (HTML report in `scripts/e2e/playwright-report/`) |

Note: supersonic-fe's jest setup is scaffolding legacy (the referenced `tests/` directory was never committed); it runs automatically once real cases exist, and is currently skipped with an explicit notice. Frontend unit tests live in `supersonic-chat-sdk`.
supersonic-fe's tsc is currently red due to ~700 pre-existing legacy type errors (never gated by any pipeline; owner-pending), and the `launchers/standalone` `@SpringBootTest` integration segment is pre-existing red as well (existing baseline, not fixed by the test workflow). Such stages are listed in `TEST_ALL_KNOWN_RED` (default `fe-tsc integration`): their failures are reported explicitly as `[known-baseline]` with counts and excluded from the exit code (`TEST_ALL_STRICT=1` turns them into hard failures); every other stage keeps running — build is decoupled from tsc and does not block on it.

### Role × stage gate (SOUL §4)

| Role | Stage | Command | Coverage | Target / limit (s) |
| --- | --- | --- | --- | --- |
| coding worker | unit | `scripts/test-all.sh unit` | full-reactor backend `mvn test` (integration classes excluded) + frontend chat-sdk jest / both packages' tsc | 180 / 300 |
| coding worker | integration | `scripts/test-all.sh integration [--modules <path>]` | @SpringBootTest segments of affected modules (default: every `@SpringBootTest` class discovered in launchers/standalone — 15 currently; `TEST_ALL_INTEGRATION_CLASSES` overrides; upstream modules compile only) | 300 / 600 |
| coding worker | smoke | `scripts/test-all.sh smoke` | core main chain: SQL parsing / dialect rewrite core modules (common, auth, headless/core) + chat-sdk jest (chat rendering core) | 180 / 300 |
| coding worker | pre-submit gate | `scripts/test-all.sh gate` | unit → integration → smoke, aggregated exit code | 600 / 900 |
| acceptance worker | e2e | `scripts/test-all.sh e2e` (plus e2e-prepare / up / down / status) | container stack + playwright (coding workers must not run) | acceptance-side SLA |

Each layer prints `measured Xs | target Ys / limit Zs → pass / over-target-but-in-limit / FAIL (over limit)`; over-limit failures count into the exit code. Pre-existing red stages default to `TEST_ALL_KNOWN_RED="fe-tsc integration"` (reported as `[known-baseline]` with counts, excluded from the exit code; `TEST_ALL_STRICT=1` makes them fail). Durations and the integration class list are overridable via `TEST_ALL_UNIT_TARGET/_LIMIT`, `TEST_ALL_INTEGRATION_TARGET/_LIMIT`, `TEST_ALL_SMOKE_TARGET/_LIMIT`, `TEST_ALL_GATE_TARGET/_LIMIT`, `TEST_ALL_INTEGRATION_CLASSES`, `TEST_ALL_INTEGRATION_MODULE` (the class list is auto-discovered from `@SpringBootTest` by default). The compatibility entries `backend` / `frontend` / `all` remain (all = backend + frontend full aggregate, no e2e). Known-baseline divergence: `backend` / `all` run the full-reactor `mvn test`, which includes the 15 pre-existing-red `@SpringBootTest` integration classes, and `cmd_backend` does not map them to `TEST_ALL_KNOWN_RED` — so `backend` / `all` exit non-zero on the current baseline; use `unit` / `gate` for baseline-aware gating (`frontend` and the frontend half of `all` share `cmd_frontend`, so the `fe-tsc` exemption still applies there).

Smoke definition: instance-boot smoke belongs to the e2e/acceptance lane; in a service-less worktree, smoke means a "unit-level core main chain" — backend tests of the SQL parse → semantic rewrite → dialect adaptor core modules, plus the chat rendering core chain (chat-sdk jest), natively finished within ≤3min.

Prerequisites: JDK 17+ and Maven 3.9+ for the backend; Node 18+ for the frontend (pnpm is bootstrapped via `npx -y pnpm@<pinned>` per repo convention, see `webapp/scripts/build-webapp.mjs`); docker (compose plugin) or podman for the e2e stack. Tool commands are overridable via `JAVA_CMD/MVN_CMD/NODE_CMD/NPM_CMD/PNPM_BIN/E2E_COMPOSE`; ports/timeout/stack details via `E2E_WEB_PORT/E2E_PG_PORT/E2E_UP_TIMEOUT/SUPERSONIC_RELEASE_DIR/E2E_PG_IMAGE/E2E_JRE_IMAGE` etc. — see the header of `scripts/test-all.sh`.

The e2e stack (`scripts/e2e/docker-compose.e2e.yml`, orchestrated by `e2e-up`, works with docker compose and podman-compose): pgvector plus a standalone bound-mount from the local release — no image builds; image defaults are official sources (override via `E2E_PG_IMAGE`/`E2E_JRE_IMAGE` for mirrors, same convention as `docker/build.env`). Re-package and `e2e-up` again to pick up changes; provide the release via `SUPERSONIC_RELEASE_DIR` (auto-detected under `assembly/build/supersonic-standalone-*`, or build it first with `assembly/bin/supersonic-build.sh standalone`). Fixture recovery keeps using `scripts/e2e/setup-env.sh` (mocks / mysql / fixtures, see `scripts/e2e/e2e-spec.md`).

## How to build and deploy

## Build and Development

Please refer to project [Docs](https://supersonicbi.github.io/docs/%E7%B3%BB%E7%BB%9F%E9%83%A8%E7%BD%B2/%E6%BA%90%E7%A0%81%E7%BC%96%E8%AF%91%E9%83%A8%E7%BD%B2/). 

## WeChat Contact

Please follow SuperSonic wechat official account:

<img src="https://github.com/supersonicbi/supersonic-website/blob/main/static/img/supersonic_wechat_oa.png" height="50%" width="50%" />
