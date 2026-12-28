# REWRITE_MULTI_TURN 改写调用点 golden 覆盖报告（item 23 同根因族补齐）

日期：2026-12-28；分支：zt8989/opt-multiturn（基线 5f5d22933）。
背景：card-fix2 验收轮（9089 accept-template 栈、dev 8b686b735 基线）四 spec e2e（agui-stream/chat-history/chatbi/management，38.3 分钟）6 过 6 败 3 未跑。根因：NL2SQLParser 的 REWRITE_MULTI_TURN 多轮改写在每轮问答真实调用 magpie 网关，真实模型把恒等透传的改写 prompt 当闲聊回答（返回"我无法访问您的数据库"之类）污染 queryText，导致解析/SQL 生成失败（chat-history①、Q1/Q2/Q3 集中失败；serial 模式连锁导致 3 条未跑）。NL2SQLParser 与夹具 prompt 均与 dev 逐字一致，属回放机制未覆盖该调用点的既有缺口。

## 一、改动清单（仅测试代码/fixtures/金样/回放资产，产品代码零改动）

| 文件 | 改动 |
|---|---|
| `scripts/e2e/fixtures/golden/llm-golden.json` | version 1→2；新增 `rewrites` 段 8 条：6 条 identity（恒等透传，rewritten==question，覆盖全部 questions 金样问法）+ 2 条 rewrite 非透传（"那对比呢"→"各公司名称的探测金额对比如何"、"那最近7天的会话数变化呢"→"最近7天每天有多少会话？"，改写文均命中 questions 金样，改写后 S2SQL 仍可零真实 LLM 回放） |
| `scripts/e2e/fixtures/s2sql_mock.py` | 新增 REWRITE_MULTI_TURN 调用点识别与 golden 回放：dev 指令形态（`#Current Question:`/`#Rewritten Question:` 段标记，提取当前问题）、夹具恒等透传形态（prompt=`{{current_question}}`，整条 user 消息即问题）；按 rewrites 金样回放（identity 原文、rewrite 金样改写文）；未命中恒等透传兜底（返回当前问题原文，绝不回显指令文本）；分派逻辑提取为模块级 `route_answer()` 便于进程内单测；请求日志增加 `rewrite` 模式字段。mapper LLM filter 路径保持历史回显行为不变 |
| `scripts/e2e/fixtures/extract_golden.java` | 新增 rewrites 段环境无关提取：同一 run 原始问法（s2_chat_query.query_text，解析前落库不受改写影响）与解析问法（s2_chat_parse.query_text，rewriteMultiTurn 改写后）相等→identity、不等→rewrite；上一份 golden 的非透传契约金样保留合并（DB 无非透传 run 时提取不丢失覆盖） |
| `scripts/e2e/e2e/golden-replay.spec.ts` | 新增改写调用点一致性用例：每条改写金样两种 prompt 形态回放断言（应答==金样 rewritten）；beforeAll 契约断言（identity/rewrite 两模式齐备、identity rewritten==question、rewrite 改写文命中 questions 金样）；恒等透传兜底回归守卫（dev 指令形态未命中金样时绝不回显指令文本——card-fix2 失败根因守卫）；改写调用 mock 日志断言（golden 来源 + rewrite 模式）。**只写未跑（owner 铁律）** |
| `scripts/e2e/e2e/support/env.ts` | goldenFile 注释补充 rewrites 段说明（无逻辑改动） |
| `.env.e2e.example` | E2E_LLM_GOLDEN_FILE 注释补充 rewrites 覆盖说明 |
| `scripts/e2e/fixtures/README-local.md` | s2sql_mock.py 条目补充改写调用点回放行为说明 |
| `scripts/e2e/e2e-spec.md` | 第 6 节过期 mock 描述（部署目录 s2sql_mock.py）更新为仓库 golden 回放版及改写覆盖 |

环境无关性：无任何新增硬编码路径/端口/镜像源。mock 端口沿用 argv 参数（缺省 18001，历史模式）；golden 文件路径走 `E2E_LLM_GOLDEN_FILE`；spec 走 `env.s2sqlMockBaseUrl`/`env.s2sqlMockLog`（E2E_S2SQL_MOCK_BASE_URL / E2E_S2SQL_MOCK_LOG）；提取走 FIXTURE_DB_*（envfix 体系，仓库根 .env.e2e 为 base、.env.podman 为覆盖层）。golden 文件通过环境串守卫（不含 127.0.0.1/host.docker.internal/localhost/端口/http(s):// 任意串）。

## 二、覆盖说明（零真实 LLM 场景）

REWRITE_MULTI_TURN 在产品内有两个消费方，本改动覆盖如下：

| 调用点 | prompt 形态 | 改写前行为 | 改写后行为（零真实 LLM） |
|---|---|---|---|
| NL2SQLParser.rewriteMultiTurn（多轮改写本体） | dev 默认改写指令（#Current Question 等 6 段标记） | 回显 prompt 前 400 字符 → 指令文本污染 queryText；绑真实网关时模型闲聊回复污染 queryText（card-fix2 失败根因） | 提取当前问题 → rewrites 金样回放（identity 原文 / rewrite 金样改写文）；未命中恒等透传兜底 |
| NL2SQLParser.rewriteMultiTurn | 夹具覆盖 prompt={{current_question}}（build_profile_fixtures.py 口径） | 回显≈恒等（截断 400 内） | rewrites 金样回放 + 全文恒等兜底（语义同前，行为显式化+日志化） |
| EmbeddingMatchStrategy LLM filter（借用 REWRITE_MULTI_TURN 模型配置） | LLM_FILTER_PROMPT | 原样回显（非数组快速失败） | 不变（显式路由，历史行为保持） |

多轮场景零真实 LLM 链路：夹具助理（agent 5/6）的 S2SQL 解析与 REWRITE_MULTI_TURN 均绑同一 chat model；当该 chat model baseUrl 指向仓库 golden mock（E2E_S2SQL_MOCK_BASE_URL 口径，经 LLM_BASE_URL_INSTANCE 注入）时——
1. 单轮问答（chatbi Q1/Q2/Q3、agui-stream、chat-history①）：改写=恒等透传（identity 金样），S2SQL=questions 金样 → 全程零真实 LLM；
2. 多轮追问（rewrites 金样，如"那对比呢"）：改写→"各公司名称的探测金额对比如何"（命中 questions 金样，双候选轮替回放）→ S2SQL 回放 → 执行，全程零真实 LLM；
3. 金样未覆盖问法：改写恒等透传兜底（不污染 queryText），S2SQL 关键词兜底（保底不挂）。

golden-replay.spec.ts（15+ 条）直接对 mock 验证上述契约：每条 questions 金样逐字段回放一致性、每条 rewrites 金样两种形态一致性、两模式契约齐备性、恒等透传兜底回归守卫、环境串守卫、mock 日志 golden 来源断言。**用例只写未执行**。

金样维护：夹具库重跑 extract_golden.java 即可刷新 questions/rewrites（identity 由 DB 实证提取；非透传 run 落库后提取的 rewritten 自动并入；DB 无非透传 run 时保留既有契约金样不丢失覆盖）。

## 三、验证证据（按 owner 铁律只跑单测，e2e 只写不跑）

1. mock 进程内功能检查（无网络、不起服务，`route_answer()` 直调 9 项）：S2SQL golden 回放不受影响、mapper filter 回显保持、dev 指令形态 identity/rewrite 金样回放、夹具透传形态 identity/rewrite 金样回放、dev 指令形态未命中恒等透传兜底（不回显指令文本）、透传形态未命中恒等兜底、空消息防护——**9/9 PASS**。
2. golden 结构校验：questions 6 条无重复、rewrites 8 条（6 identity + 2 rewrite）、identity⟺rewritten==question、rewrite 改写文全部命中 questions 金样——PASS；环境串守卫（不含任何 host/端口/协议串）——PASS。
3. `extract_golden.java` javac 编译通过；rewrites 保留合并逻辑（previousRewriteGoldens + unqstr）进程内直调验证：正确读出 2 条非透传契约金样、缺失文件安全返空——PASS。
4. 前端 `tsc --noEmit`（scripts/e2e）：0 错误（golden-replay.spec.ts 新增用例与 env.ts 注释改动均通过）。
5. 后端 `mvn -B test`：common 模块 171/171（1 skipped）全绿；headless-core 44 条中 `OracleAdaptorTest.appendLimitShouldAppendRownumCap` 1 条失败——**经 git stash 干净树复跑确认为本分支既有失败**（appendLimit 期望 SQL 包裹顺序 vs 实现 WITH 外提差异，与本次改动无关；本次未触碰任何 Maven 编译的 Java 代码），其余模块全绿。

## 四、四 spec 38.3 分钟耗时复盘与提速点清单（报告级，未实施）

耗时构成（15 条：6 过 6 败 3 未跑）：失败集中 chat-history①、chatbi Q1/Q2/Q3，根因为改写调用真实网关闲聊回复污染 queryText → 解析失败。失败用例按 playwright `timeout=300s` × `retries`（本机 1/CI 2）+ trace/screenshot 开销计，6 条失败约消耗 18~25 分钟，是 38.3 分钟的最大头；serial 模式失败连锁产生 3 条 skip（时间损失小但覆盖损失大）；成功用例单条 1~3 分钟（每问 LLM 往返：改写 1 次 + S2SQL×STRICT/MODERATE×self-consistency 多路 + 失败后 ALL mapMode 重试一轮）。

可落地提速点（按预期收益排序）：

1. **【本次已落地】改写调用点纳入 golden 回放**：多轮/单轮问答全程零真实 LLM——消除真实网关 RTT（每问改写 1 次 + S2SQL 多路×mapMode 循环）与非确定性闲聊回复；6 条失败根因消除后，超时×重试开销（18~25 分钟）直接消失，同时消除 retries 触发与 3 条 skip 的覆盖损失。预期 38.3 分钟 → 约 8~12 分钟。
2. **零 LLM 确定后收紧 playwright 预算**：`timeout 300_000→120_000`、`retries`（非 CI）1→0——mock 回放毫秒级，超时/重试预算不再需要为真实 LLM 留余量；失败暴露更快。
3. **固定等待改条件等待**：chat-history① reload 后 `waitForTimeout(5000)`、② `waitForTimeout(8000)`+reload+`waitForTimeout(3000)`、chatbi `waitForTimeout(1500)`、session-tree `waitForTimeout(5000)`、thinking-levels/agui 多处 500ms/15ms 轮询——合计每 spec 可省 15~60s。改为 waitForSelector/waitForResponse/AG-UI 事件断言。
4. **spec 级并行**：management（2 条纯页面渲染）、chat-history、golden-replay（纯 HTTP）与 chatbi/agui 串行链互不依赖；现 `workers:1 + fullyParallel:false` 全局串行。拆 project/`--shard` 并行后四 spec 墙钟 ≈ 最长单链而非求和。
5. **浏览器上下文复用**：chat-history①②、agui 浏览器用例各自 `browser.newPage()/newContext()` → 复用 storageState context，每用例省 2~5s 启动。
6. **fullPage 截图收敛**：chat-history① before/after、agui 多处 fullPage 截图为秒级开销，改 viewport 或 only-on-failure。
7. **失败路径用例的固定等待**：chat-history②（不可达 LLM agent）已用 timeOut=5s/maxRetries=0 的专用模型，但仍有 8s 固定等待——可等 RUN_ERROR/RUN_FINISHED 事件到位即断言。
8. **夹具预算外置**：setup-env.sh mocks/mysql/fixtures 与 extract_golden 重跑保持在跑测前的一次性准备（不计入 playwright 时长），跑测入口只做幂等探测（mock 端口探测、夹具存在性探测）。
9. **（结构性，测试侧不可改，记录备查）** 产品解析每数据集按 STRICT/MODERATE/LOOSE mapMode 循环 + self-consistency 多路调用在零真实 LLM 后降为内存级毫秒开销，不再构成瓶颈。

## 五、复现与运维

- mock 启动：`scripts/e2e/setup-env.sh mocks`（仓库版 s2sql_mock.py，golden 回放）。
- golden 刷新：`java -cp extract_golden.java:<pg_jar> extract_golden.java [输出路径]`（FIXTURE_DB_* envfix 参数；identity 由 DB 实证，非透传契约金样自动保留合并）。
- 一致性校验（e2e，由验收助手执行）：`npx playwright test e2e/golden-replay.spec.ts`。
