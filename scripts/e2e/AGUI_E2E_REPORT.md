# AG-UI 全链路流 E2E 验收报告（feat/ag-ui-a2ui-stream）

日期：2026-12-24；环境：WSL 本地 Docker 部署（`~/supersonic-deploy/docker-compose.local.yml`，postgres + standalone + nginx webapp），mock LLM 为自建 OpenAI 兼容服务（`s2sql_mock.py` @18001，固定返回可执行的 S2SQL）。

## 用例清单与结果

| 套件 | 用例 | 结果 |
|---|---|---|
| `scripts/e2e/e2e/agui-stream.spec.ts` | HTTP：LLM 路径完整事件链（TOOL_CALL 各阶段 → STATE → RESULT → a2ui → FINISHED） | ✓ |
| | HTTP：规则路径（disableLLM=true）走通完整事件链 | ✓ |
| | HTTP：旧端点 `/api/chat/query/parse/stream` 已退役（404） | ✓ |
| | HTTP：runId 幂等（重复 runId → RUN_ERROR `duplicate_run_id`） | ✓ |
| | 浏览器：问答出图走 AG-UI 流（0 次 REST parse/execute），A2UI 组件渲染 | ✓ |
| `scripts/e2e/e2e/chatbi.spec.ts`（主链路走查，经 AG-UI 流） | 登录 admin | ✓ |
| | 新对话 | ✓ |
| | Q1「哪位用户的消息最多？」SUCCESS + 命中 john + count≥100 | ✓ |
| | Q2「最近7天每天有多少会话？」按天聚合 + 折线图（日期在 X 轴、单系列、无图例） | ✓ |
| `scripts/e2e/e2e/management.spec.ts` | 大模型管理 /llm 列表渲染且含实例配置模型 | ✓ |
| | 助理管理 /agent 列表渲染且含目标助理 | ✓ |

全套（含 origin/dev join 图守卫合并后的最终代码，playwright 12 用例）一次性全绿：setup 登录 + agui-stream 5 + chatbi 4（新对话/Q1/Q2/Q3 join 图守卫回归，Q1–Q3 经 AG-UI 流走 REST 等价载荷断言）+ management 2（大模型管理/助理管理）。dev 的 e2e 支撑层（7fe14038b reduceAgUiStream）已按真实 AG-UI 事件契约核对可用，仅保留了其实现并补 openChatPage 可选 agentId 参数；此前一轮失败均为环境因素（E2E_AGENT_ID 误配到 agent 6 / 知识索引重启后重建期），与协议实现无关。

单测/构建：后端 `ChatStreamServiceImplTest`(7) + `ChatQueryControllerEndpointTest`(2) 全绿；chat-sdk jest 29/29；`tsc --noEmit` 与基线完全一致（701 条存量，0 新增）；`mvn package` / chat-sdk rollup / supersonic-fe max build 全部成功。

## curl 事件流样例（完整文件见同目录 agui-stream-sample-sse*.txt）

请求：`POST /api/chat/query/stream`，体 `{"queryText":"各公司名称的探测金额是多少","chatId":1,"agentId":6}`

```
RUN_STARTED →
TOOL_CALL_START/ARGS/END × schema_mapping → intent_parse → sql_generate → sql_correct → sql_translate →
STATE_SNAPSHOT {queryId, candidates:[{parseId,s2sql,dataSet,confidence}]} →
TOOL_CALL_*(sql_execute) →
TOOL_CALL_RESULT {queryId:54, rowCount:1, columns:[公司名称,探测金额]} →
STATE_DELTA [{/finalSql: WITH t_4 AS ... SELECT company_name, SUM(probe_amount) ...}, {/queryId:54}, {/executeState:SUCCESS}] →
CUSTOM a2ui × 3（surface.create + chart + table）→ RUN_FINISHED
```

规则路径（`disableLLM:true`）与「切换候选」run（仅 `{"queryId":59,"parseId":1}`，0 次 parse、只 sql_execute）均验证通过；执行结果 `{"company_name":"微软","probe_amount":1000}` 来自服务端执行，SQL 未经过前端。

## 可重复运行

```bash
cd scripts/e2e
npm install
cp ../.env.e2e.example ../.env.e2e   # 填 E2E_BASE_URL/账号/AGENT_ID 等
npx playwright test                  # 全量；或 agui-stream.spec.ts / chatbi.spec.ts 单套
```
