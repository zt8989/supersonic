[English](README.md) | [日本語版](README_JP.md) | [文档中心](https://supersonicbi.github.io/)

# SuperSonic

**SuperSonic融合Chat BI（powered by LLM）和Headless BI（powered by 语义层）打造新一代的BI平台**。这种融合确保了Chat BI能够与传统BI一样访问统一化治理的语义数据模型。此外，两种BI新范式都从中获得收益：

- Chat BI的Text2SQL生成通过检索语义数据模型得到增强。
- Headless BI的查询接口通过支持自然语言API得到拓展。

<img src="https://github.com/supersonicbi/supersonic-website/blob/main/static/img/supersonic_ideas.png" height="75%" width="75%" />

通过SuperSonic的问答对话界面，用户能够使用自然语言查询数据，系统会选择合适的可视化图表呈现结果。SuperSonic不需要修改或复制数据，只需要在物理数据模型之上构建逻辑语义模型（定义指标/维度/实体/标签，以及它们的业务含义、相互关系等），即可开启数据问答体验。与此同时，SuperSonic被设计为可插拔的框架，采用Java SPI机制来扩展定制功能。

<img src="https://github.com/supersonicbi/supersonic-website/blob/main/static/img/supersonic_demo.gif" height="100%" width="100%" />

## 项目动机

大型语言模型（LLM）如ChatGPT的出现正在重塑信息检索的方式，引领数据分析领域的一种新范式，被称为Chat BI。为了实现Chat BI，学术界和工业界主要关注利用LLM的能力将自然语言转换为SQL，通常称为Text2SQL或NL2SQL。尽管一些方法显示出有希望的结果，但它们在大规模实际应用中的可靠性还不足。

与此同时，另一种新兴范式被称为Headless BI，它专注于构建统一的语义数据模型，并引起了广泛的关注。Headless BI通过一个通用的语义层来实现，通过开放的API公开一致的数据语义。

从我们的角度来看，Chat BI和Headless BI的融合有潜力在两个方面增强Text2SQL的能力：

1. 将数据语义（如业务术语、列值等）纳入提示词中，使LLM能够更好地理解语义，以**减少幻觉**。
2. 将高级SQL语法（如连接、公式等）的生成从LLM卸载到语义层，以**减少复杂度**。

为了验证上述想法，我们开发了SuperSonic项目，并将其应用在实际的内部产品中。与此同时，我们将SuperSonic作为一个可扩展的框架开源，希望能够促进数据问答对话领域的进一步发展。

## 开箱即用的特性

- 内置Chat BI界面以便*业务用户*输入数据查询。
- 内置Headless BI界面以便*分析工程师*构建语义模型。
- 内置基于规则的语义解析器，在特定场景（比如DEMO演示、集成测试）可以提升推理效率。
- 支持文本输入联想、多轮对话、查询后问题推荐等高级特征。
- 支持三级权限控制：数据集级、列级、行级。

## 易于扩展的组件

SuperSonic的整体架构和主流程如下图所示：

<img src="https://github.com/supersonicbi/supersonic-website/blob/main/static/img/supersonic_components.png" height="65%" width="65%" /> 

- **模型知识库(Knowledge Base)：** 定期从语义模型中提取相关的模式信息，构建词典和索引，以便后续的模式映射。

- **模式映射器(Schema Mapper)：** 将自然语言文本在知识库中进行匹配，为后续的语义解析提供相关信息。

- **语义解析器(Semantic Parser)：** 理解用户查询并抽取语义信息，生成语义查询语句S2SQL。

- **语义修正器(Semantic Corrector)：** 检查语义查询语句的合法性，对不合法的信息做修正和优化处理。

- **语义翻译器(Semantic Translator)：** 将语义查询语句翻译成可在物理数据模型上执行的SQL语句。

- **问答插件(Chat Plugin)：** 通过第三方工具扩展功能。给定所有配置的插件及其功能描述和示例问题，大语言模型将选择最合适的插件。

- **问答记忆(Chat Memory)：** 将历史的查询轨迹进行封装，可被召回作为few-shot样例嵌入提示词。

## 快速体验

启动前需配置当前部署独立的 JWT 签名密钥：

```bash
export SUPERSONIC_JWT_SECRET="$(openssl rand -hex 64)"
```

只生成一次，私下保存，并在重启和同一部署的多个实例间复用。
缺失、格式错误、过短或仍使用公开默认值的密钥会被启动校验拒绝。
自定义配置可通过 `s2.authentication.token.appSecret` 设置 `appKey:secret` 映射。

### 线上环境体验
访问http://117.72.46.148:9080 注册新用户体验. 请勿修改系统配置。我们每周末定期重启重置配置。

### Docker部署
- 安装好Docker以及docker-compose
- 下载docker-compose.yml；执行命令：wget https://raw.githubusercontent.com/tencentmusic/supersonic/master/docker/docker-compose.yml
- 执行："docker-compose up -d"
- 在浏览器访问http://localhost:9080 开启探索

### Docker 镜像：前后端构建分离 + 运行分离

两个生产镜像分别独立构建、独立运行（前端静态资源由 nginx 镜像服务并反代 API 到后端镜像；后端镜像不再打包任何前端产物）：

```bash
# 仅构建后端镜像（默认 tag docker.io/library/supersonic-standalone:local）
podman compose --env-file docker/build.env -f docker/docker-compose.build.yml build supersonic-standalone
# 仅构建前端镜像（默认 tag docker.io/library/supersonic-webapp:local）
podman compose --env-file docker/build.env -f docker/docker-compose.build.yml build supersonic-webapp
# 或一次全建：去掉服务名即可；标准 Docker 平台用 docker compose（命令等价）

# 等价的直接 build 命令（详见各 Dockerfile 头注释）：
podman build --layers -t docker.io/library/supersonic-standalone:local -f docker/Dockerfile.standalone .
podman build --layers -t docker.io/library/supersonic-webapp:local     -f docker/Dockerfile.webapp .
```

- 镜像源 ARG 默认官方；国内值经 `docker/build.env` 注入（仅公共镜像源地址等非机密项，不含密码/secret）。podman-compose 1.6.0 有已知 quirk（会把 build.dockerfile 相对路径二次拼接到 context 上），podman 构建回退上方直接 build 命令即可。
- 镜像分层缓存：fe-deps/be-deps 依赖层只看清单文件，改源码不重拉依赖；改任一模块只重建该层及下游层。

两个镜像的部署栈（PG + 后端 + 前端 nginx，nginx 为唯一入口、后端不暴露宿主端口）见 `docker/deploy/README.md`。

### 本地构建

SuperSonic自带样例的语义模型和问答对话，只需以下三步即可快速体验：

- 从[release page](https://github.com/tencentmusic/supersonic/releases)下载预先构建好的发行包
- 运行 "assembly/bin/supersonic-daemon.sh start"启动standalone模式的Java服务
- 在浏览器访问http://localhost:9080 开启探索

### 存量库数据库升级（PostgreSQL）

用旧版本数据卷升级到当前代码时，库结构可能与 `launchers/standalone/src/main/resources/db/schema-postgres.sql` 漂移（如缺列、索引定义过时）。PostgreSQL 部署请：

- 执行一次迁移脚本：`psql -h <host> -U <user> -d <database> -f launchers/standalone/src/main/resources/config.update/sql-update-postgres.sql`（语句幂等，重复执行安全）；
- 升级前可选先用 `scripts/pg-schema-check.sh` 校验（以 `schema-postgres.sql` 为权威对比 `information_schema`，输出差异清单与 ALTER 建议）；
- MySQL 部署继续使用既有 `config.update/sql-update-mysql.sql`。

## 大模型超时与重试（意图解析失败排查）

ChatBI 的意图解析由大模型生成 S2SQL。大模型调用失败（超时、网络、鉴权等）时，解析会返回 FAILED 终态并携带真实原因（前端展示「意图解析失败 + 原因」，不再永久转圈），失败终态同时落库到 `s2_chat_query.parse_state` / `parse_error_msg`（存量库请执行 `config.update/sql-update-*.sql` 迁移脚本）。

相关配置项：

| 配置项 | 位置 | 默认值 | 说明 |
|---|---|---|---|
| 超时时间(秒) | 模型管理 → 编辑大模型（`ChatModelConfig.timeOut`） | 60 | 单次大模型 HTTP 请求的超时时间 |
| HTTP 重试次数 | `ChatModelConfig.maxRetries`（无 UI 字段，随 config 存于 `s2_chat_model.config`） | 3 | langchain4j 客户端在单次请求失败（含超时/5xx）后的重试次数 |
| 解析召回轮数 | `s2.recall.max.retries`（见 `launchers/standalone/src/main/resources/s2-config.yaml`） | 3 | 大模型返回的 SQL 不可用时换温度重试的轮数；大模型调用本身失败时不消耗轮数 |

耗时上界：大模型调用失败时，解析的最坏耗时 = `timeOut × maxRetries`（流式开启时为空闲超时语义，见下节「AG-UI 事件协议与 A2UI 组件目录」；同步回退时按本公式）；调用成功但 SQL 不可用时 ≈ `timeOut × maxRetries × s2.recall.max.retries`。前端请求超时为 120s（chat-sdk `REQUEST_TIMEOUT_MS`），部署时请保证 `timeOut × maxRetries` 小于它（例如 timeOut=30、maxRetries=3 → 90s），否则前端会先于后端超时并显示「解析请求超时」提示（同样不会永久转圈）。

## AG-UI 事件协议与 A2UI 组件目录

Chat 问答全链路提供**单一编排流接口**：`POST /api/chat/query/stream`（`text/event-stream`，带 `runId` 幂等）。前端只发问句与上下文（`queryText`、`chatId`、`agentId`、`dataSetId`、`queryFilters`），**SQL 永远不经过前端**——服务端驱动解析各阶段，解析完成后自动执行 top-1 候选（或前端通过 STATE 里的候选发起「切换候选」新 run，入参只带 `parseId`），执行结果与图表数据转成 A2UI 渲染消息。事件信封按 AG-UI 规范（SSE `event:` + JSON `data:`），所有事件带 `runId`、`timestamp`、`schemaVersion`。旧的自定义 `/api/chat/query/parse/stream` 事件方案（thinking_*/message_*）已退役，不做兼容；REST `parse/execute/queryData` 保留作回退与其他调用方。

事件清单（`chat/server` `AgUiEventType`，示例见 `webapp` e2e 用例）：

```
event: RUN_STARTED        data: {"threadId": <chatId>}                                  // run 开始
event: TOOL_CALL_START    data: {"toolCallId":"...","toolCallName":"schema_mapping"}    // 阶段开始
event: TOOL_CALL_ARGS     data: {"toolCallId":"...","delta":"{...}","metadata":{...}}   // 阶段增量与元数据
event: TOOL_CALL_END      data: {"toolCallId":"..."}                                    // 阶段结束
event: STATE_SNAPSHOT     data: {"snapshot":{"queryId":100,"candidates":[{"parseId":1,"s2sql":"...","dataSet":"...","confidence":0.9}]}}  // 解析完成：候选列表
event: STATE_DELTA        data: {"deltaOps":[{"op":"add","path":"/finalSql","value":"..."},{"op":"add","path":"/queryId","value":100},{"op":"add","path":"/executeState","value":"SUCCESS"}]}  // 最终 SQL、执行状态
event: TOOL_CALL_RESULT   data: {"content":{"queryId":100,"rowCount":10,"columns":[{"name":"部门","type":"varchar","bizName":"department"}]}}  // 执行结果
event: CUSTOM             data: {"name":"a2ui","value":{...A2UI 消息...}}               // 渲染
event: RUN_FINISHED       data: {}                                                      // 正常结束（RUN_ERROR 之后不再发）
event: RUN_ERROR          data: {"code":"llm_call_failed","message":"真实原因"}          // 失败终态
```

阶段名固定为 `schema_mapping` / `intent_parse` / `sql_generate` / `sql_correct` / `sql_translate` / `sql_execute`；ARGS 的 `metadata` 放候选 S2SQL 片段、纠正/翻译结果等。大模型文本输出走 AG-UI 的 `TEXT_MESSAGE_*`（预留，当前链路不产生），不再造 thinking_*/message_* 自定义事件。

正常事件顺序：`RUN_STARTED → TOOL_CALL_*（schema_mapping → intent_parse → sql_generate → sql_correct → sql_translate）→ STATE_SNAPSHOT → TOOL_CALL_*(sql_execute) → TOOL_CALL_RESULT → STATE_DELTA → CUSTOM(a2ui)* → RUN_FINISHED`；任何失败落 `RUN_ERROR`（带真实 code/message）并作为终态。

**keep-alive 与空闲超时**：后端每 15s 发一条 SSE 注释行（`: keep-alive`）；前端对任意字节重置空闲倒计时（默认 30s，chat-sdk `AG_UI_STREAM_IDLE_TIMEOUT_MS` 可配），超时不回退（避免重复解析）；流不可用（HTTP 错误）或 `RUN_ERROR` 时前端自动回退 REST。

**A2UI 组件目录**（CUSTOM 事件 `name: "a2ui"`，`value.action = surface.create | component.create`，组件目录受限、不引入任意 HTML，渲染集中在 chat-sdk `A2uiRenderer`）：

| 组件 | 字段 | 说明 |
|---|---|---|
| `chart` | `queryId`、`chartType`（bar/pie/line/table 推荐）、`columns`、`data` | 图表（含推荐图表类型） |
| `table` | `queryId`、`columns`、`data` | 数据表格 |
| `text` / `markdown` | `content` | 文本 / Markdown 总结 |
| `metric_card` | `title`、`value`、`queryId` | 单指标卡片 |
| `candidate_selector` | `candidates`（parseId/S2SQL/数据集） | 候选切换，点击发起「切换候选」新 run（只带 parseId） |

## 会话树数据模型（issue #75）

Chat 持久层新增**只追加的会话树**，与旧表并存（`s2_chat_query` / `s2_chat_parse` 照常写入，`/history/get` 等旧接口行为不变，parse_info 每候选一行不覆盖）。节点永不 UPDATE/DELETE——一切变化都是「追加新节点 + 移动 leaf 指针」。同父多子即分支：切候选、修 S2SQL、错误重试都是长新分支，不丢弃历史。

```sql
CREATE TABLE IF NOT EXISTS s2_chat_node (
  id          varchar(40) PRIMARY KEY,
  chat_id     bigint      NOT NULL,
  run_id      varchar(64),
  parent_id   varchar(40),
  seq         bigint      NOT NULL,          -- UNIQUE(chat_id, seq)，FOR UPDATE 下按 node_count+1 分配
  type        varchar(32) NOT NULL,          -- session|message|custom|model_change|thinking_level_change|context_edit
  payload     jsonb        NOT NULL,         -- H2 为 TEXT，MySQL 为 JSON
  created_at  timestamp   NOT NULL DEFAULT CURRENT_TIMESTAMP,
  created_by  varchar(64)
);
CREATE TABLE IF NOT EXISTS s2_chat_tree (
  chat_id     bigint PRIMARY KEY,
  agent_id    bigint,
  leaf_id     varchar(40),                   -- 活跃链 = leaf → session 根回溯
  node_count  bigint NOT NULL DEFAULT 0,
  updated_at  timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
);
```

节点 payload（完整 DDL 见 `launchers/standalone/src/main/resources/db/schema-*.sql`，存量库升级见 `config.update/sql-update-*.sql`）：

- `session`——根节点，每会话一条：`{version, chatId, agentId, title, createdBy}`。
- `message`——`system`（完整系统提示词全文 + `hash`；与活跃链最新 system 节点 hash 相同则不追加，agent 配置/数据集绑定/工具集变化都会改变 hash；未变时 run 条目带 `promptRef` 指向它）；`user`（两个 text 块：问题 + `<system-reminder>` 动态召回块，前端只渲染第一个块）；`assistant`（一次 LLM 调用：thinking/text/toolCall 块 + `meta`（provider/model/token 用量，来源 langchain4j `ChatResponse.tokenUsage()`，拿不到的字段省略不造数；流中逐字只走 SSE，流结束整段落一条））；`toolResult`（`{toolCallId, name, status, output, costMs}`）。
- `custom`——`run`（started/finished/error，error 带真实 `error.code/message/stage`，另有 `promptRef`/`promptHash`）；`state`（候选 id 快照）；`candidate`（渲染子集 + `parseId` 引旧表兜底）；`a2ui`（op + v1.0 信封 body，重建重放用）；`ui-action`（`switch_candidate`/`correct_sql`/`retry`/`feedback`——fork 触发器：parent=当前 leaf，leaf 移动后触发新 run）；`summary`/`context_edit`（仅定义类型常量，预留）。
- `model_change`/`thinking_level_change`——agent 模型或思考档相对最近一次 run 变化时追加。

行为：写入路径挂在流式编排器（`SessionTreeRecorder`）上，功能开关 `chat.session.tree.enabled`（默认 `true`）；记录器任何失败只记日志、不影响流。历史刷新重建按开关从活跃链取该 queryId 最近一次 run 片段重放其 `a2ui` 节点；旧会话无树节点时回退旧表确定性重建（PR #73 机制），不回填。REST：`GET /api/chat/session/{chatId}/tree`（fork 点 + 分支摘要）与 `POST /api/chat/session/{chatId}/leaf`（`{nodeId}`；第一期仅服务端能力，候选时间线/切回交互后置；允许回退任意历史节点，旧分支保留）。LLM 上下文还原（活跃链 message 序列）为服务端方法，供审计/回放，不暴露 REST。已知取舍：self-consistency 多路调用 token 用量只落一条（首路为代表）；数据集内部 schema 变化在未改变 agent 数据集绑定时不会轮换 system hash。

## 一键测试（worktree 测试工作流）

仓库提供环境无关的一键测试入口 `scripts/test-all.sh`（Windows/cmd 用 `scripts\test-all.cmd`）：
路径、端口、密钥一律经参数/环境变量注入，不硬编码本机环境；缺依赖/缺工具时给出明确提示，绝不静默失败。

### worktree 创建即就绪（Orca setup hook）

新建 Orca worktree 会自动完成测试环境准备：仓库根 `orca.yaml` 把 `scripts.setup` 接到 `scripts/orca/setup-worktree.sh`（仓库级参数在 `scripts/orca/worktree-setup.conf`，机器差异在 gitignored 的 `scripts/orca/setup.local.conf`；详见 `scripts/orca/README.md`）。
hook 从主检出补缺 gitignored env 并为本 worktree 派生唯一端口/库名/compose 项目名（绝不占用宿主机 9080 主栈）、安装 webapp 与 `scripts/e2e` 依赖、检查后端工具链。
它是**唯一**的环境/依赖准备入口（不再有第二套 `worktree-setup` 脚本）：`scripts/test-all.sh prepare` 直接委托同一个 hook，测试命令默认复用 hook 装好的 `node_modules`（缺失才装，`--install` 可强制重装），不会重复安装依赖。

### 命令与覆盖范围

| 命令 | 覆盖 | 说明 |
| --- | --- | --- |
| `scripts/test-all.sh check` | 依赖预检 | 只检查 java/maven/node/pnpm/容器引擎，不安装、不跑测试 |
| `scripts/test-all.sh prepare` | 环境准备 | 委托 `scripts/orca/setup-worktree.sh`（Orca hook）；hook 缺失时回退为「预检 + 安装 webapp 依赖」 |
| `scripts/test-all.sh backend` | 后端单元测试 | 全模块 `mvn test`；`--modules common,chat` 只测指定模块（含上游 `-am`，`--exact` 关闭）；`--` 后参数透传给 mvn |
| `scripts/test-all.sh frontend` | 前端 jest + tsc + build | supersonic-chat-sdk：jest（CI 模式单次）+ tsc；supersonic-fe：tsc + build:os-local + verify-bundle；`--install/--skip-install/--skip-jest/--skip-tsc/--skip-build` 可分段 |
| `scripts/test-all.sh all` | backend + frontend | 不含 e2e |
| `scripts/test-all.sh e2e-prepare` | e2e 环境准备 | 容器引擎预检、`scripts/e2e` npm 依赖、`.env.e2e` 引导（从模板复制并指向容器栈端口）、playwright chromium |
| `scripts/test-all.sh e2e-up` / `e2e-down [--purge]` / `e2e-status` | e2e 容器栈一键起停 | 独立 compose 项目：宿主端口缺省取 hook 派生的 `.env.e2e` / `docker/deploy/.env` 值（无则 19080 / 25432），**绝不占用宿主机 9080**；独立库（`supersonic_e2e`、独立数据卷）+ 首次 `e2e-up` 随机生成密钥（`scripts/e2e/e2e-stack.env`，已 gitignore） |
| `scripts/test-all.sh e2e` | e2e 全流程 | prepare + 起栈 + playwright 跑用例；**owner 铁律：编码 worker 禁止执行**，由独立验收助手运行（HTML 报告见 `scripts/e2e/playwright-report/`） |

注：supersonic-fe 的 jest 是脚手架遗留（引用的 `tests/` 目录从未入库），有真实用例时会自动运行，当前明确跳过并提示；前端单测在 `supersonic-chat-sdk`。
supersonic-fe 的 tsc 当前因约 700 个存量遗留类型错误为红，`launchers/standalone` 的 `@SpringBootTest` 集成段也是既有红（均属既有基线、本工作流不修产品代码）：这两类阶段列入 `TEST_ALL_KNOWN_RED`（默认 `fe-tsc integration`），失败时显式标为 `[known-baseline]` 并计数、不计入退出码（`TEST_ALL_STRICT=1` 可提升为硬失败）；其余阶段照常执行，build 与 tsc 解耦、互不阻断。

### 角色 × 阶段门禁（SOUL §4）

| 角色 | 阶段 | 命令 | 覆盖 | 目标 / 上限（秒） |
| --- | --- | --- | --- | --- |
| 编码助手 | 单测 | `scripts/test-all.sh unit` | 后端全 reactor `mvn test`（排除集成类）+ 前端 chat-sdk jest / 两包 tsc | 180 / 300 |
| 编码助手 | 集成 | `scripts/test-all.sh integration [--modules <path>]` | 受影响模块 @SpringBootTest 段（默认自动发现 launchers/standalone 下全部 @SpringBootTest 类——当前 15 个，`TEST_ALL_INTEGRATION_CLASSES` 可覆盖；upstream 仅编译不重复跑单测） | 300 / 600 |
| 编码助手 | 冒烟 | `scripts/test-all.sh smoke` | 核心主链路：SQL 解析/方言改写核心模块（common, auth, headless/core）+ chat-sdk jest（聊天渲染核心链） | 180 / 300 |
| 编码助手 | 提交前总门禁 | `scripts/test-all.sh gate` | unit → integration → smoke 顺序聚合退出码 | 600 / 900 |
| 验收助手 | e2e | `scripts/test-all.sh e2e`（及 e2e-prepare / up / down / status） | 容器栈 + playwright 用例（编码 worker 禁跑） | 验收侧口径 |

判定：每层跑完打印「实测 X s | 目标 Y s / 上限 Z s → 达标 / 达限超目标 / FAIL（超上限=不通过）」，超上限计入退出码。
既有红阶段默认 `TEST_ALL_KNOWN_RED="fe-tsc integration"`（显式标为 `[known-baseline]` 并计数、不计入退出码；`TEST_ALL_STRICT=1` 提升为硬失败）。
时长与集成类名单可用 `TEST_ALL_UNIT_TARGET/_LIMIT`、`TEST_ALL_INTEGRATION_TARGET/_LIMIT`、`TEST_ALL_SMOKE_TARGET/_LIMIT`、
`TEST_ALL_GATE_TARGET/_LIMIT`、`TEST_ALL_INTEGRATION_CLASSES`、`TEST_ALL_INTEGRATION_MODULE` 覆盖（集成类默认自动发现 `@SpringBootTest`）。
兼容入口 `backend` / `frontend` / `all` 保持可用（all = backend + frontend 全量聚合，不含 e2e）。口径差异：`backend` / `all` 的后端段是全 reactor `mvn test`（含既有红的 15 个 `@SpringBootTest` 集成类），`cmd_backend` 不套用 `TEST_ALL_KNOWN_RED` 豁免，当前基线下必然非 0；需要既有红豁免的门禁请用 `unit` / `gate`（`frontend` 与 `all` 的前端段共用 `cmd_frontend`，`fe-tsc` 豁免仍生效）。

冒烟口径说明：需要起实例的冒烟归 e2e/验收车道；worktree 无服务环境下的冒烟采用「单元级核心主链路」——
后端跑 SQL 解析 → 语义改写 → 方言适配的核心模块单测，前端跑聊天渲染核心链（chat-sdk jest），可在 ≤3min 内原生完成。

### 依赖前提

- 后端：JDK 17+、Maven 3.9+。
- 前端：Node 18+（构建链按仓库约定经 `npx -y pnpm@<固定版本>` 引导，本机 pnpm 版本无关，见 `webapp/scripts/build-webapp.mjs`）。
- e2e：docker（含 compose 插件）或 podman（`podman compose` / `podman-compose`）；跑用例另需 chromium（`e2e-prepare` 自动安装，`E2E_SKIP_BROWSER_INSTALL=1` 可跳过）。
- 工具命令可整体覆盖：`JAVA_CMD/MVN_CMD/NODE_CMD/NPM_CMD/PNPM_BIN/E2E_COMPOSE`；端口/超时/栈细节：`E2E_WEB_PORT/E2E_PG_PORT/E2E_UP_TIMEOUT/SUPERSONIC_RELEASE_DIR/E2E_PG_IMAGE/E2E_JRE_IMAGE` 等，全部见 `scripts/test-all.sh` 头部说明。

### e2e 容器栈

`scripts/e2e/docker-compose.e2e.yml`（由 `e2e-up` 编排，docker compose / podman-compose 通用）：
pgvector + 本地 release bind-mount 的 standalone，不构建镜像（改代码重打包后 `e2e-up` 即生效）。
镜像缺省官方源（国内镜像源同 `docker/build.env` 约定经 `E2E_PG_IMAGE`/`E2E_JRE_IMAGE` 注入）。
standalone release 用 `SUPERSONIC_RELEASE_DIR` 注入（自动探测 `assembly/build/supersonic-standalone-*`；
否则先跑 `assembly/bin/supersonic-build.sh standalone` 并显式指定）。夹具恢复沿用 `scripts/e2e/setup-env.sh`
（mocks / mysql / fixtures，见 `scripts/e2e/e2e-spec.md`）。

## 如何构建和部署

请参考项目[文档](https://supersonicbi.github.io/docs/%E7%B3%BB%E7%BB%9F%E9%83%A8%E7%BD%B2/%E6%BA%90%E7%A0%81%E7%BC%96%E8%AF%91%E9%83%A8%E7%BD%B2/)。

## 微信联系方式

欢迎关注微信公众号：

<img src="https://github.com/supersonicbi/supersonic-website/blob/main/static/img/supersonic_wechat_oa.png" height="50%" width="50%" />
