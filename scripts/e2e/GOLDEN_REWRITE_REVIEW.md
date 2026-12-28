# 独立 code review：REWRITE_MULTI_TURN 金样覆盖改动（opt-multiturn 工作区）

- 审查人：独立 review worker（不参与交付实现）
- 日期：2026-12-28；分支 zt8989/opt-multiturn（HEAD 5f5d22933，为 origin/dev 祖先；审查对象＝9 文件工作区增量）
- 边界遵守：未执行 e2e；未占用/触碰 9080/9089 容器栈；未合并任何分支；只跑只读命令与单测/tsc/javac 核验
- **总结论：PASS**（7 项硬性清单全部通过；4 条 minor 建议不阻塞）

## 逐项结论

### 1) 环境无关性 — PASS
- golden-replay.spec.ts 全部经 `env.s2sqlMockBaseUrl / env.s2sqlMockLog / env.goldenFile`（E2E_S2SQL_MOCK_BASE_URL / E2E_S2SQL_MOCK_LOG / E2E_LLM_GOLDEN_FILE）注入；无 host/端口字面量。
- s2sql_mock.py：端口/日志路径走 argv、golden 走 `E2E_LLM_GOLDEN_FILE`（缺省脚本相对路径）；新增行无硬编码。
- extract_golden.java：FIXTURE_DB_URL/USER/PASSWORD + GOLDEN_OUTPUT 环境注入（127.0.0.1:5432 缺省与 grant_model_vis.java 同为既有惯例，非本次新增）。
- llm-golden.json 实测不含 127.0.0.1 / host.docker.internal / localhost / http(s):// / :18001 / :9080 任意串；spec 内环境串守卫用例与之一致。
- 新增行硬编码全量扫描（git diff + 正则：localhost/127.0.0.1/host.docker/盘符路径/端口/镜像源/平台命令）零命中（唯一 grep 命中为 `ps.executeQuery()` 误报 `\.exe`）。
- `.env.e2e.example` 改动为纯注释；与 .env.e2e base + .env.podman 覆盖层语义一致（.env.podman 未改动）。
- 既有缺省（/tmp 日志、18001、FIXTURE_DB localhost 缺省）为历史模式且均可覆盖，非本次回归。

### 2) 覆盖正确性（恒等透传兜底 + 非透传契约） — PASS
- 对齐产品代码实证：`NL2SQLParser.rewriteMultiTurn`（chat/server/.../NL2SQLParser.java:174-208）将指令模板填充后以单条 user 消息发送（无 S2SQL JSON 格式后缀），模型应答写入 `parseContext.getRequest().setQueryText(...)` —— 与报告声称的 queryText 污染点逐字一致。
- mock 分派顺序 S2SQL_FORMAT_MARK → LLM_FILTER_MARK → answer_rewrite 可证明安全：产品改写指令与 EmbeddingMatchStrategy.LLM_FILTER_PROMPT 均不含 S2SQL 格式标记（实测字符串均为 False）。
- 恒等透传兜底：未命中金样时返回从 `#Current Question:` 段提取的当前问题原文；独立复刻 9 项进程内分派测试 **9/9 PASS**（含 dev 形态未命中兜底 + 四个指令段标记不存在断言，与新 spec 回归守卫同一口径）。
- 非透传契约：2 条 rewrite 金样改写文均命中 questions 金样（结构校验通过），回放行为与金样一致（dev/夹具两形态实测均返回金样 rewritten）。
- spec 的 `rewriteInstructionPrompt` 与产品 REWRITE_MULTI_TURN_INSTRUCTION 段标记逐段一致（Role/Task/Rules/Current Question/Current Mapped Schema/History Question/History Mapped Schema/History SQL/Rewritten Question）。

### 3) 改动范围（零产品代码） — PASS
- 9 文件（8 改 + 1 新增 GOLDEN_REWRITE_COVERAGE.md）全部位于 scripts/e2e/** 与 .env.e2e.example。
- `git diff origin/dev...HEAD` 为空（HEAD 是 origin/dev 祖先），全部审查对象为工作区增量；唯一 .java 文件（extract_golden.java）为 scripts/ 下脚本资产，非 Maven 构建产物。

### 4) 金样资产质量 — PASS
- version 1→2、_comment 说明 rewrites 语义；questions 6 条与 extract_golden.java QUESTIONS 常量逐条一致、无重复。
- rewrites 8 条＝6 identity（rewritten==question 全部成立）+ 2 rewrite（改写文命中 questions）；无重复问法；键名/结构与 extract_golden.java v2 输出完全一致。
- 提取侧合并保留逻辑（previousRewriteGoldens + unqstr）进程内直调验证：当前金样读出 2 条契约金样、缺文件安全返空、unqstr 转义往返正确。
- 金样库为单文件治理（无独立 manifest 文件），v2 与既有治理口径一致。

### 5) spec 只写未跑 — PASS
- scripts/e2e 下无 test-results/、playwright-report/、.last-run.json（且均已被 .gitignore 覆盖）；无 mock HTTP 请求日志痕迹；与报告"用例只写未执行"声明一致。

### 6) 抽查声称验证 — PASS（3 项抽查）
- `tsc --noEmit`（scripts/e2e）：复跑 0 错误。
- mock 分派 9/9：独立复刻（不经 HTTP 直调 route_answer）9/9 PASS，与报告 §三.1 一致。
- mvn 既有失败：`OracleAdaptorTest.appendLimitShouldAppendRownumCap` 复跑失败，失败形态与报告 §三.5 逐字一致（期望 WITH 外层包裹 vs 实际 WITH 外提）；该测试属 headless/core 产品代码，本次零 Java 产品改动 → 与本改动无关，"既有"成立。
- extract_golden.java javac `-encoding UTF-8` 编译通过（exit 0）。

### 7) §四 提速点清单 — 合理（报告级意见，非阻塞）
- 9 条中 8 条为测试侧可落地（第 9 条明确标注结构性/记录备查，处理正确）；前提与 playwright.config.ts 实况相符（workers:1、fullyParallel:false、retries CI?2:1、timeout 300s）与 7 处 waitForTimeout。
- 收益排序合理：消除 6 条失败的超时×重试开销（18~25 分钟）为最大头、估算 38.3→8~12 分钟方向正确（数值待 e2e 重跑实证）。
- 第 4 条并行化与"chatbi/agui 串行链"约束的表述自洽。

## 差异提示（给协调者，非交付物缺陷）
- 任务描述中"mvn 523 条中 14 失败"数字未出现在交付报告；报告 §三.5 记录的是 common 171 绿 + headless-core 1 既有失败 + 其余绿。已抽查报告所载失败为真且既有；523/14 口径建议协调者与交付侧核对出处。

## Minor 建议（不阻塞）
1. `answer_rewrite` 空消息防护分支（`content[:400]` 回显）：极端情形（改写指令中当前问题段为空）会回显指令文本，违反"绝不回显"不变量的退化路径；产品实际不会发空当前问题，建议改为返回空串或仅透传形态回显。
2. extract_golden 的 rewrites 段以 s2_chat_query 定位 run、questions 段以 s2_chat_parse 定位：最新 run 无 parse 行时 rewrites SKIP 而 questions 保留旧金样（覆盖收缩、已注释说明），可考虑统一口径或在 SKIP 信息中提示。
3. Windows JDK17（GBK 缺省编码）下 javac 需显式 `-encoding UTF-8`；§五 复现命令可补该参数（Java 18+ 无此问题）。
4. golden-replay.spec.ts beforeAll 上方残留一条无关的 `eslint-disable-next-line playwright/no-skipped-test` 注释（复制残留，无害）；两形态用例的 dummy history 固定为"各公司名称的探测金额是多少"，mock 契约不受影响，仅可读性建议。
