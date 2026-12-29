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

## 如何构建和部署

请参考项目[文档](https://supersonicbi.github.io/docs/%E7%B3%BB%E7%BB%9F%E9%83%A8%E7%BD%B2/%E6%BA%90%E7%A0%81%E7%BC%96%E8%AF%91%E9%83%A8%E7%BD%B2/)。

## 微信联系方式

欢迎关注微信公众号：

<img src="https://github.com/supersonicbi/supersonic-website/blob/main/static/img/supersonic_wechat_oa.png" height="50%" width="50%" />
