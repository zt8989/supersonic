# e2e LLM 金样（golden fixtures）与回放使用说明

> owner 决议（2026-12-26）：e2e 验收助手不再调用真实大模型。验收通过的 LLM 响应录制为金样，
> 之后验收以 replay 模式直接回放。本文说明开关、目录、金样清单与未覆盖场景。

## 1. 模式开关（后端 LLM 客户端边界）

配置项 `s2.e2e.llm.mode`（`E2eLlmProperties`，`common` 模块）：

| 值 | 行为 |
| --- | --- |
| `live`（默认） | 与历史一致，直连大模型 |
| `record` | live 调用的同时把请求/响应对落盘金样（含流式分片；apiKey 等敏感串脱敏） |
| `replay` | 不外呼任何大模型：场景 key 优先 → 归一化 prompt 指纹兜底匹配金样；未命中快速失败（`E2eReplayMissingException`，报出场景名/指纹），**禁止静默回源** |

覆盖方式（任选其一，spring profile / 环境变量 / 启动参数均可）：

```yaml
# application-e2e.yaml（spring profile 覆盖）
s2:
  e2e:
    llm:
      mode: replay
      fixtures-dir: /path/to/golden-llm-fixtures
```

```bash
# 环境变量（relaxed binding）
S2_E2E_LLM_MODE=replay S2_E2E_LLM_FIXTURES_DIR=/path/to/golden-llm-fixtures \
  ./assembly/bin/supersonic-daemon.sh start

# 或启动参数
java -jar ... --s2.e2e.llm.mode=replay --s2.e2e.llm.fixtures-dir=/path/to/fixtures
```

- 默认 `fixtures-dir` 为 `./scripts/e2e/fixtures/llm`（相对工作目录）；独立验收部署建议用环境变量指到金样目录。
- 拦截边界：`dev.langchain4j.provider.ModelProvider`（`getChatModel` / `getChatStreamingModel` /
  `getChatStreamingModelIfSupported`），即 `OnePassSCSqlGenStrategy` 经 `AiServices.create(...)`
  等全部 chat 模型调用链的最外层；embedding 模型不在拦截范围。
- 场景 key 透传链路：请求头 `X-E2E-Scenario` → `E2eScenarioFilter`（HTTP 线程）→ AG-UI 流式
  `ChatStreamServiceImpl` 提交工作线程前快照回填 → 模型包装实例创建时捕获（parallelStream/线程池切换不影响）。

## 2. replay 匹配规则

1. 请求带 `X-E2E-Scenario`（如 `agui-join-probe`）→ 找 `fixtures-dir/<scenario>.json`；
   文件内多份记录时优先按指纹匹配未消费记录，仅剩 1 条未消费时按序兜底；
   记录消费完自动进入下一轮（支持 Playwright 用例级失败重试）。
2. 未带场景 key → 按归一化 prompt 指纹在全部金样文件中匹配。
3. 都未命中 → 快速失败，异常消息含 scenario / fingerprint / fixturesDir / 可用指纹清单。

**归一化指纹口径**（`E2eLlmFingerprints.java` ↔ `build_llm_golden_from_logs.py` 双侧一致，
由 `E2eGoldenFixtureConsistencyTest` 守护）：ISO 日期→`#D#`（验收日期漂移免疫）→
截断 langchain4j “You must answer strictly …” 结构化输出后缀 → 空白折叠 → SHA-256。

## 3. record 用法（验收侧补录一轮）

1. 部署实例以 `S2_E2E_LLM_MODE=record` + `S2_E2E_LLM_FIXTURES_DIR=<可写目录>` 启动；
2. e2e 请求逐用例携带 `X-E2E-Scenario: <场景名>`（Playwright 侧在 request/页面请求头注入）；
3. 跑完全部用例后，`fixtures-dir` 下即生成 `<场景名>.json`，随仓库提交；
4. 落盘前自动脱敏：`sk-…` key、`Bearer …` token、`apiKey` 字段值 → `***REDACTED***`。

## 4. 已提取金样清单（seed，来源：验收通过产物）

生成脚本：`scripts/e2e/fixtures/build_llm_golden_from_logs.py`（本目录 `seed-*.json`，31 条去重交互 / 7 个场景）。
提取源为 `release-e2e-agui` 验收部署的 `logs/s2-llm.log`（keyPipeline modelReq/modelResp，共 21 对）
及同线早期部署目录的两份备份 `s2-llm.log`（10 对）。
`logs/dump-stream-*.sse` 为 AG-UI 前端事件转储（RUN_* / a2ui 事件），不含模型层请求/响应，
故未从该类文件提取（其中可读到的解析结果与 s2-llm.log 响应一致，仅作交叉核对）。
种子金样的响应为 LLM 结构化输出还原的 `{"thought":…,"sql":…}`，`fingerprint` 与运行日期无关（#D# 归一）：

| 场景文件 | 记录数 | 问题 |
| --- | --- | --- |
| `seed-各公司名称的探测金额是多少.json` | 21 | AG-UI 主链路（join 探测数据集，多轮验收聚合） |
| `seed-各公司员工都有多少人.json` | 1 | demo 数据集 |
| `seed-国风流派歌手.json` | 2 | 歌手数据集 |
| `seed-按部门统计超音数的访问人数.json` | 1 | demo 数据集 |
| `seed-超音数总数是多少.json` | 1 | demo 数据集（COUNT(*) 形态） |
| `seed-过去30天访问次数最高的部门top3.json` | 1 | demo 数据集（时间范围 + topN） |
| `seed-近15天超音数访问次数汇总.json` | 4 | demo 数据集（时间范围聚合） |

已知前提漂移：`rec-艺人的粉丝数是多少.json` 录制时助理误绑 winbuddy 数据集（缺艺人语义），
响应为「无法生成有效SQL」；缺口 #1 修复（E2E 艺人信息数据集绑定）后该指纹对应的前提 prompt
不再出现，保留作考古，待 record 轮按新绑定补录替换。运行时拦截由 `golden/llm-golden.json`
的「艺人的粉丝数是多少」精样（python mock 按问法回放）承担。

注意：种子金样按「无场景 key + prompt 指纹」即可命中（无需 X-E2E-Scenario）；
但 OnePassSCSqlGenStrategy 的 prompt 含 Schema/SideInfo/动态 exemplar，语义层或夹具一旦变化指纹即漂移，
验收侧应优先按用例补录 `X-E2E-Scenario` 场景金样（见 §3）。

## 5. 调用点覆盖进度（Round C 复盘缺口 #3 后：8/9 已接入 mock+金样或确认无需 chat-LLM 金样）

| 调用点 | 触发条件 | 覆盖状态（缺口 #3 后） |
| --- | --- | --- |
| `PlainTextExecutor`（闲聊直答） | 助理启用 PlainText 且问题不走 BI 解析 | ✅ 已覆盖：`rec-unscoped.json`（"Hi there" 指纹金样）+ mock 原样回显 |
| `DataInterpretProcessor`（数据解读流式） | 助理开启数据解读 | ✅ 已覆盖（缺口 #3）：`rec-data-interpret.json`（场景 key `rec-data-interpret`）+ mock `answer_call_site` 分流 + `ChatLlmCallSiteGoldenTest`（prompt 全文/指纹/契约/replay 端到端）；流式分片形态（streamChunks）待 record 轮补采 |
| `ErrorMsgRewriteProcessor`（错误话术改写） | 助理开启错误改写，解析失败且非 LLM_CALL_FAILED | ✅ 已覆盖（缺口 #3）：`rec-error-msg-rewrite.json` + mock 分流 + 同上单测 |
| `EmbeddingMatchStrategy` LLM 增强（`s2.mapper.embedding.use-llm-enhance`） | 映射歧义时 | ⚠️ 默认关闭（当前夹具不触发）；开启时 mock 原样回显 → mapper filter 拿到非数组响应快速失败（不挂起主链路）；确定性回放需 record 补样 |
| `LLMSqlCorrector` / `LLMPhysicalSqlCorrector` | 语义修正器启用 LLM 变体（S2SQL_CORRECTOR/PHYSICAL_SQL_CORRECTOR + text2SQLType.enableLLM） | ✅ 已覆盖（缺口 #3）：`rec-llm-sql-corrector.json` / `rec-llm-physical-sql-corrector.json` + mock opinion JSON 分流 + `CorrectorLlmCallSiteGoldenTest` |
| `NL2SQLParser` 多轮 QueryRewrite | `s2.parser.multi-turn.enable=true` | ⚠️ 默认关闭；开启时 mock 原样回显 = 恒等改写（确定性），无额外金样需求 |
| `MemoryReviewTask`（后台 60s 定时） | 实例有记忆待审且 MEMORY_REVIEW 启用 | ✅ 已覆盖（缺口 #3）：`rec-memory-review.json`（无场景 key，指纹兑底命中）+ mock 分流（OUTPUT_PATTERN 合规应答）+ 同上单测（含 replay 场景命中/缺失快败） |
| `LLMSemanticModeller` / `AliasGenerateHelper` | 管理端建模/别名生成 | ➖ 不在 e2e 验收范围（e2e 不含管理端建模），无需补录 |
| thinking-levels 系列透传断言 | 请求体 `reasoning_effort` 透传 | ✅ 已覆盖（缺口 #1）：E2E 艺人信息数据集夹具 + 确定性绑定（thinking-levels.spec 按名称发现）+ openai_mock 随仓库 + golden/llm-golden.json 艺人问法精样 |

补充：`QueryRecommendProcessor` / `MetricRecommendProcessor`（owner 缺口清单提及）经代码核验
为 **embedding 相似度路径**（ExemplarService.recallExemplars / MetaEmbeddingService.retrieveQuery），
不经 ModelProvider chat 模型边界，不属于 chat-LLM 金样机制拦截范围；其确定性由夹具 embedding
store（固定问法/指标向量）保证，无需指纹金样。

金样种子再生成：`python3 scripts/e2e/fixtures/synth_call_site_goldens.py`（--check 仅校验）；
mock 行为离线自检：`npm run mock:selftest`（20 项断言：golden 回放/多候选轮替/关键词兑底/
§5 分流形状/分支优先级）。运行变量与代表值不一致时指纹兑底不命中，验收侧以 record 模式
跑一轮即可按真实 prompt 覆盖校准（金样文件与指纹自一致性由上述单测钉住）。

## 6. 单测与守护

- `common` 模块 `E2eReplayChatModelTest`：replay 命中（场景 key / 指纹）、未命中快速失败（含缺失场景文件）、
  record 落盘（含脱敏与无场景归档）、流式 record/replay 分片形态。
- `common` 模块 `E2eGoldenFixtureConsistencyTest`：种子金样指纹可用 Java 归一化口径逐条重算（Python/Java 一致性）、
  aiMessageJson 可反序列化、真实读取金样端到端 replay 命中。
- `chat/server` 模块 `ChatStreamServiceImplTest.streamPropagatesE2eScenarioIntoExecutorThreadAndCleansUp`：
  X-E2E-Scenario 从 HTTP 线程透传到流式工作线程。
- 归一化口径改动必须双侧同步（`E2eLlmFingerprints.java` + `build_llm_golden_from_logs.py`）并重跑以上单测。
