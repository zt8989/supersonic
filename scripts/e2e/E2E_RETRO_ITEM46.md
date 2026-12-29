# item 46：e2e 复盘优化收口报告（item 40 × item 23 两轮验收）

基线：gitee/dev `095162b69`（item 40 右括号修复合入后的最新 HEAD）。本文是两轮验收复盘的
收口文档：耗时/冗余步骤清单（附证据）、可落地优化项与落地状态、金样/夹具覆盖现状、
串行锁守卫排查结论（守卫侧修）。实施细节见 `E2E_OPT_ROUNDC_IMPL_REPORT.md`（Round C
实施报告，items 1-9）与 `GOLDEN_REWRITE_COVERAGE.md`（REWRITE_MULTI_TURN 金样覆盖）。
（两文均在 scripts/e2e/ 下）

## 一、两轮验收耗时/冗余步骤清单（证据）

### item 40（右括号验收，release-e2e-item40/）

| 步骤 | 实测 | 证据 | 冗余点 |
|---|---|---|---|
| 镜像构建（分层 Dockerfile.standalone） | fe 全链缓存命中，后端容器内 mvn 48.5s | build-item40.log（14 stage 全 "Using cache"，产物 `supersonic-standalone:item40-94ce23114`） | 分层+`--layers` 缓存后已非大头；早期轮次 6GiB VM OOM 打断构建/9080 app 的教训由 preflight 防复发 |
| e2e 第 1 轮 | 8 过/3 败/9 未跑，56.5s | e2e-run1.log | golden-replay mock 日志断言失败（日志路径写偏，环境问题）+ serial 组失败连锁 9 条 did not run |
| e2e 第 2 轮 | Q1 25.4s / Q2 55.8s / Q3 31.9s；golden-replay 同点再败 | e2e-run2.log | 每问 LLM 往返（改写+S2SQL 多路×mapMode）占 25-56s/问；同一环境缺陷让整轮重跑 |
| e2e 第 3 轮 | v3 workflow 浏览器用例 1.4m 超时；Q1 26.1s 败 | e2e-run3.log | 浏览器用例超时预算按真实 LLM 留 300s，失败放大墙钟 |
| e2e 第 4 轮 | 2 败（agui LLM 链 33.5s+39.6s 重试、Q2）/1 flaky（Q1）/7 未跑，4.4m | e2e-run4.log | agui LLM 链、Q1/Q2 仍受真实 LLM 非确定性摆布；serial 组整组重跑 |

**结构性冗余**：同一验收共 4 轮 e2e，其中 3 轮的失败源于两个可固化问题（mock 日志路径
写偏、真实 LLM flaky），叠加 serial 整组重跑，浪费 3 整轮 + 每轮内 7~9 条 did not run。

### item 23（ORDER BY 验收，mojarra/.acceptance/）

| 步骤 | 实测 | 证据 | 冗余点 |
|---|---|---|---|
| 镜像构建 | podman server 构建中途死亡，BUILD_EXIT=125 | build.log：`archive/tar: write too long` → `io: read/write on closed pipe`（6GiB VM 内存峰值打死 podman server） | 全新上下文首次构建无缓存可吃 + VM 内存未释放；需 prune/停 9080/停 oracle 后分层重建 |
| mvn 单测 | launchers-standalone [ERROR]，包装脚本 EXIT=0 | mvn-test.log 尾部 `[ERROR] ... -rf :launchers-standalone` vs `END: ... EXIT=0` | 夹具 .cmd 未透传 mvn 退出码（失败被吞，浪费一轮才发现） |
| e2e 启动方式 | `call npx playwright test e2e/chatbi.spec.ts e2e/golden-replay.spec.ts` | e2e-acc23.cmd | 外层 cmd 包装启动——验收报告串行锁守卫只识别到外层 cmd、未识别内部 playwright（见 §四） |
| 后续 e2e 轮 | 四 spec 38.3 分钟，6 过/6 败/3 未跑 | GOLDEN_REWRITE_COVERAGE.md 背景 | REWRITE_MULTI_TURN 真实网关闲聊回复污染 queryText；失败用例 300s×retries 烧 18~25 分钟 |

## 二、可落地优化项与落地状态（均在 dev `095162b69`）

| # | 优化项 | 状态 | 证据/预期收益 |
|---|---|---|---|
| 1 | 分层镜像构建 + `--layers` 缓存（改哪层建哪层，fe/deps 层跨轮复用） | 已落地（`b3a89cd52` 等） | item40 build.log 实证：fe 链全缓存命中，后端仅 48.5s；每轮验收不再全量重建 |
| 2 | 构建前置自检 preflight（引擎/基础镜像/ignore/NUL/NODE_OPTIONS 内存帽检查，fail-fast 报全单） | 已落地（`c9e4394b2`） | OOM/上下文坏件在开工前暴露，不再烧半轮构建才发现 |
| 3 | LLM 回放机制（live/record/replay 边界开关 + 金样体系） | 已落地（`4b716807e` 起） | e2e 零真实 LLM 的基础设施 |
| 4 | 金样缺口补齐：thinking 夹具、transition 脱离真实网关、§5 全调用点 mock 化、金样库治理（manifest 指纹三元组 + retired 机制 + 校验器） | 已落地（`0871d75f9`/`ba5d2b53b`/`0a1065375`/`24e6ea276`） | 过时金样显式 retired（2 条），不再静默漂移 |
| 5 | REWRITE_MULTI_TURN 多轮改写金样（6 identity + 2 非透传，恒等透传兜底绝不回显指令文本） | 已落地（PR !3） | Q1/Q2/Q3 + 多轮追问全程零真实 LLM；预期 38.3 分钟 → 8~12 分钟（超时×重试 18~25 分钟直接消失） |
| 6 | 固定 sleep 条件化（spec×4 + setup-env.sh mysql 就绪等待，间隔≤5s+超时上限+报因） | 已落地（`14ca1288c`） | 每 spec 省 15~60s |
| 7 | xhigh poll 收窄（事件到达即返回 + 超时透传归因） | 已落地（`15719a06b`） | 原 300s×2 空轮询占 thinking 套件 59% → 事件驱动 |
| 8 | session-tree ② 快败自检（不重试，附 fixture-selfcheck.json + 检查清单） | 已落地（`589dfd194`） | 失败从"烧满预算"变秒级快败 |
| 9 | env profile 单源化（进程 env > 覆盖层 > base > 默认；.env.podman 裁剪为纯差异） | 已落地（`d319542c0`） | golden-replay mock 日志路径等机器值不再手写入库（两轮共同痛点 ③） |
| 10 | 构建/验证并行两 lane（run-verify-parallel，--dry-run，禁止 e2e 进 test lane） | 已落地（`be32e525c`） | 构建与单测墙钟取 max 而非求和 |
| 11 | run-manifest 可观测性（stage 耗时/镜像 ID/金样版本/git HEAD） | 已落地（`982e2bfe9`） | 每轮验收耗时构成自动留档，复盘不再靠手工扒日志 |
| 12 | 环境无关性整改 12 处（9080/Chrome 路径/C:/tmp/挂载源/端口/lsof 等全参数化） | 已落地（`f9d6f24cb`） | 验收 worker 不再因机器差异导出源码/手改脚本（两轮共同痛点 ②） |
| 13 | serial 组拆分：serial 只包浏览器走查，HTTP 契约用例独立，失败不整组重跑 | 已落地（`23559ff82`） | ≈90s 冗余消除；did not run 连锁损失消除 |
| 14 | playwright 预算收紧（timeout 300s→120s、非 CI retries 1→0） | **未实施** | 依赖零真实 LLM 先行（本轮已达成），下一轮验收可收紧、失败暴露更快 |
| 15 | spec 级并行/分片、浏览器上下文复用、fullPage 截图收敛 | **未实施** | GOLDEN_REWRITE_COVERAGE.md §四 4~6 条；改动面在 playwright 工程形态，留下一轮 |
| 16 | 双轨镜像构建并行（backend/frontend 分轨） | **显式延后** | Round C 复审 §5-6 结论：改动面大、当前收益低于已完成项 |

## 三、金样/夹具现状（目标：全量金样化、零真实 LLM）

- **调用点全覆盖**：S2SQL 生成（questions 金样 7 问法，含 Q1/Q2/Q3 及改写后问法）、
  REWRITE_MULTI_TURN 多轮改写（rewrites 8 条：6 identity + 2 非透传，恒等透传兜底）、
  mapper LLM filter（回显）、SQL/物理 SQL corrector、data interpret、error msg rewrite、
  memory review、thinking 链路、transition 用例——`fixtures/openai_mock.py` 按
  E2E_LLM_GOLDEN_FILE 回放，`s2sql_mock.py` 按调用点分流（route_answer 20/20 自检）。
- **金样库治理**：manifest 25 条（llm-golden 1 / agui-sse active 3 + retired 2 /
  llm-fingerprint 19），指纹+全文+元数据三元组，`npm run golden:validate` 守门。
- **本轮修复（dev 合入后发现的缺口）**：PR !3 将 llm-golden.json 升到 v2（新增 rewrites 段）
  但 manifest 指纹未刷新、校验器仍是 v1-only → dev HEAD 上 `golden:validate` 2/62 失败
  （指纹漂移 + 结构不识别）。已修：manifest 指纹刷新至 v2 全文（sha256:5c2c02…cfb）、
  校验器支持 v2 并固化 rewrites 契约（identity⟺rewritten==question、非透传改写文精确命中
  questions 金样），两条负路径验证拒绝、62/62 复绿。教训：金样格式升级必须与 manifest/
  校验器同 commit 原子变更，`golden:validate` 应进验收门禁。

## 四、串行锁守卫排查结论（守卫侧修，不动守卫）

现象（item 23）：验收报告守卫只识别到外层 cmd 包装、未识别内部 playwright，串行锁未写。

代码路径差异（证据）：
1. 仓库内 e2e 全部经 cmd/bat 包装启动：`scripts/e2e/run-e2e-detached.bat`、
   `run-e2e-podman.bat`（`call npm run test:e2e > log 2>&1`），item 23 的
   `.acceptance/e2e-acc23.cmd`（`call npx playwright test …`）同形态；
2. 进程树上顶层进程是 `cmd.exe /c <脚本>`，playwright（node）是其子进程；
3. 守卫若按顶层命令行/进程名匹配 e2e 特征，只能看到 cmd 包装 → 判定"非 e2e"→ 不写锁。

建议（由守卫侧实施）：守卫改按**进程树**判定（递归匹配子进程中的 node/playwright/
`playwright.config` 特征），或约定包装脚本启动时主动落锁标记文件（如
`%TEMP%\e2e-serial.lock` + PID/时间戳），守卫读标记判占。注意 playwright 配置自身已
`workers:1 + fullyParallel:false`（套件内串行），守卫锁管的是**多验收并发**这一层。

## 五、本轮验证（全程未跑 e2e，单测门禁内）

| 验证 | 结果 | 耗时 |
|---|---|---|
| `npm run golden:validate`（真实库） | 62/62 通过 | 0.6s |
| 负路径 a：identity 金样 rewritten≠question（临时副本） | 校验器正确拒绝 | <1s |
| 负路径 b：非透传改写文未命中 questions 金样（临时副本） | 校验器正确拒绝 | <1s |
| `npm run mock:selftest`（route_answer 进程内 20 项） | 20/20 通过 | 0.7s |
| `node --check validate-golden-manifest.mjs` | 通过 | <0.1s |

（对照组：修复前 dev HEAD `golden:validate` 为 2/62 失败——指纹漂移 + v1-only 结构检查。）

## 六、遗留

1. 优化项 14~16 未实施（见 §二，均需下一轮：预算收紧依赖零 LLM 先行已满足）。
2. 串行锁守卫修复在守卫侧（§四），本轨道不动守卫。
3. e2e 实际执行验收（金样化后的全量实测耗时验证）由验收 worker 在其栈上进行；本分支
   交付代码 + 单测/静态校验证据。
