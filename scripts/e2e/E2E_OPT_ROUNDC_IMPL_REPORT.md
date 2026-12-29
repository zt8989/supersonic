# Round C e2e 优化清单实施报告（items 1-9）

**分支**：`zt8989/e2e-opt-roundc`（基于 origin/dev `5f5d22933`）· 初版 9 commit + 复审修复 5 commit · 工作树 clean（报告文件除外）

## 复审修复（code review FAIL → 修复，请求复审）

| # | commit | 复审项 | 修复内容 |
|---|---|---|---|
| 1 | `0a133c349` | HIGH | .env.podman fixture 段字节级还原：FIXTURE_DB_URL 库名、DATASOURCE_JDBC_URL host 从 d319542c0^ 的 git 原块程序化回填（初版裁剪时误写 supersonic/supersonic_pg）；与 podman-compose.yml POSTGRES_DATABASE/服务名一致性断言 True/True 通过 |
| 2 | `18d29caa8` | MEDIUM-a | manifest eventSequence 从 SSE 全文重新生成（38 事件全序，不折叠连续重复帧，新增 eventCount 元数据）；校验器新增「eventSequence==文件实际事件序列逐事件一致」断言；折叠版（32 token，即原缺陷形态）负路径验证被正确拒绝 |
| 3 | `00bb1c0c3` | MEDIUM-b + MINOR-b | thinking-levels 删 agent 5 魔数/艺人歌手正则/dataSetIds:[3] 兜底 → 夹具绑定前置断言 fail-fast（报全量绑定清单+修复指向）；env.ts mock base URL 删 host.docker.internal 兜底 → requireEnv 必填（缺失报变量名，已功能验证）；env mini-parser 对齐 dotenv 语义（行内注释剥除/引号内保留/空串显式置空，9 断言功能测试通过） |
| 4 | `1a3b6d86a` | MINOR | waitForTree 轮询容忍瞬时错误（计数+超时报因披露）；up.py 端口注释澄清（PODMAN_GATEWAY_PORT=网关 19080 与 compose E2E_APP_HOST_PORT=后端 19081 是两个变量） |
| 5 | `23559ff82` | §5-4 | 串行组拆分交付：agui-stream serial 只包浏览器走查组，HTTP 契约用例独立，失败重试不再整组重跑（≈90s 冗余消除） |

**§5-6 显式延后**：双轨镜像构建并行（backend/frontend 分轨）本次不实施——改动面大（Containerfile/构建编排重构）、当前收益低于已完成项，显式延后至下一轮优化；本轮 item 7 已交付「容器构建与原生单测并行」。

**复审修复验证**：tsc 全绿（pnpm 布局零错误；npm 布局仅 origin/dev 既有的 agui.ts rxjs 产物）；golden 校验器 16/16（新增 eventSequence 断言）；env↔compose 一致性断言 True/True；分层 parser 9 断言功能测试；全程未跑 e2e。
**铁律遵守**：全程未跑 e2e；未触碰 `e2e-accept-agui` worktree 与其容器栈（金样 SSE 仅从部署目录 logs 只读复制）；验证全部为类型检查/语法检查/合成夹具上的 dry-run/podman 只读查询。

## Commit 清单

| # | commit | 项 |
|---|---|---|
| 1 | `c9e4394b2` | item 1 构建前置自检（preflight-container-build.mjs + .dockerignore 补 NUL 排除） |
| 2 | `15719a06b` | item 2 xhigh poll 收窄 + 透传归因（waitForEffortEvents + E2E_MOCK_EVENT_TIMEOUT_MS/E2E_MOCK_POLL_INTERVAL_MS） |
| 3 | `36b877424` | item 3 金样 manifest 归并（指纹+全文三元组 + dump-stream-c1.sse 入库 + 旧样例 retired + validate-golden-manifest.mjs） |
| 4 | `589dfd194` | item 4 session-tree ② 快败自检（fixture-selfcheck.json + 检查清单，不重试） |
| 5 | `14ca1288c` | item 5 固定 sleep 条件化（spec×4 + setup-env.sh mysql 就绪等待；间隔≤5s+超时上限+报因） |
| 6 | `d319542c0` | item 6 env profile 单源化（env.ts/envfix.py 分层加载；.env.podman 裁剪为覆盖层；去 dotenv） |
| 7 | `be32e525c` | item 7 构建/验证并行（run-verify-parallel.mjs，两 lane 并发互不阻塞，--dry-run） |
| 8 | `982e2bfe9` | item 8 run-manifest 可观测性（stage 耗时/镜像 ID/金样版本/git HEAD） |
| 9 | `f9d6f24cb` | item 9 环境无关性整改（12 处实例全修，含任务点名的 2 处） |

## 各项落地说明与环境无关性自检

### item 1 构建前置自检 — `scripts/e2e/preflight-container-build.mjs`（npm run preflight:container-build）
- 6 项检查全跑完再退出（fail-fast 报完整清单）：①上下文形态（pom.xml+webapp/）②引擎可用+基础镜像在本地（**镜像名从 Containerfile FROM 行解析，脚本不写死镜像 ref**；内部 stage 引用/scratch 自动排除）③.containerignore/.dockerignore 在场且含 node_modules/.git/target/NUL 关键排除 ④上下文内无 Windows 保留名文件（NUL/CON/PRN/AUX/COM1-9/LPT1-9，带极简 gitignore 匹配跳过 node_modules 等）⑤Containerfile 含 NODE_OPTIONS=--max-old-space-size（c6 OOM 实证防复发）。
- 环境无关：`--context/--containerfile/--engine`（E2E_BUILD_CONTEXT/E2E_CONTAINERFILE/E2E_CONTAINER_ENGINE）全参数注入；podman|docker 双引擎。
- 验证：对真实仓库上下文+真实 Containerfile 跑通（首跑正确报出 .dockerignore 缺 NUL 排除 → 修复后 6/6 通过、exit 0）；合成坏上下文 5/6 失败清单+exit 1；缺失 Containerfile exit 2。顺手在仓库 `.dockerignore` 补 NUL/NUL.*/e2e 产物排除（commit 1 内）。

### item 2 xhigh poll 收窄 + 透传归因 — `support/thinking.ts` + `thinking-levels.spec.ts`
- 原 3 处 `expect.poll(..., {timeout: 300_000})`（300s×2 空轮询占套件 59%）替换为 `waitForEffortEvents(tag, modelName)`：**事件到达即返回**；轮询间隔默认 2s（硬上限 5s），超时默认 120s，均可注入（E2E_MOCK_EVENT_TIMEOUT_MS/E2E_MOCK_POLL_INTERVAL_MS，env.ts 校验非法值即抛）。
- 超时必须透传归因：报错含「哪个事件没来（CASE 标记+模型名）、mock 日志路径、CASE 标记是否已写入、日志尾部 40 行、三条排查指向（实例是否发起 LLM 调用/mock 进程存活与可达/助理绑定指针）」。
- 环境无关：旋钮全走分层配置；外层 test.setTimeout 改为 `300_000 + env.mockEventTimeoutMs` 不再写死 600s。
- 验证：tsc 全绿（下述唯一错误为 origin/dev 既有）。

### item 3 金样归并 — `fixtures/golden/manifest.json` + `golden/sse/dump-stream-c1.sse` + `validate-golden-manifest.mjs`
- manifest 每条金样 = **指纹+全文+元数据三元组**：fingerprint=sha256(全文，换行归一 LF，跨 CRLF checkout 稳定)；content.file=全文存放处；meta=kind/format/status/来源/事件序。
- llm/golden 两套格式归并：`kind=llm-golden`（llm-golden.json，回放/校验消费方不动）与 `kind=agui-sse`（SSE 全事件流）统一登记。
- **dump-stream-c1.sse 入库**为首个新事件序 active 金样（REASONING_* 思考块 + a2ui 三节点分期 + RESULT 终态，manifest 里固化完整 eventSequence 串）；漂移的 `agui-stream-sample-sse*.txt` 标 `status=retired` + retiredReason + supersededBy，不删除。
- 校验器（npm run golden:validate，纯 fs 无需实例）：version/id 唯一/指纹↔全文一致（防静默漂移）/active 金样无 host/端口/协议串（环境无关硬检查）/llm-golden 结构/agui-sse 首尾帧完整/retired 必须有淘汰原因。e2e-spec.md 新增 §8 文档。
- 验证：真实库 15/15 通过；合成篡改指纹的 manifest 正确报「样例已漂移」；SSE 样例经扫描确认不含 host/端口串。

### item 4 session-tree ② 快败自检 — `session-tree.spec.ts`
- 候选分支 <2 时**立即失败，无任何内部轮询/重试**：先直连夹具 mock 探针（连发两次同问法验「对比」交替），连同树摘要（nodeCount/forkPoints/candidateForkFound/agentId/mock 地址）附 `fixture-selfcheck.json`，错误消息给 4 条检查清单（mock 交替、self-consistency>=2 对齐、助理绑夹具模型、E2E_TREE_QUESTION 覆盖口径）。
- 环境无关：探针地址用 env.s2sqlMockBaseUrl；探针仅走失败路径（不污染正常轮替奇偶）。
- 验证：tsc 全绿。

### item 5 固定 sleep 条件化
- session-tree：4 处 `setTimeout(5s/15s/20s/30s)` → `waitForTree(label, predicate)`（轮询≤5s+超时上限+超时报因：哪个条件未满足、最后树摘要、实例日志指向）；① reload 后 5s 固定 sleep 删除（后续 expect 条件等待覆盖）。
- chat-history：5s/8s/3s → 条件等待（A2UI renderer 可见/失败原因文本可见）。
- chatbi Q2：1.5s 动画 sleep → `expect.poll` 等 ECharts option series 就绪（内容条件，非时间）。
- thinking.ts：搜索过滤 300ms 删除（click 自动等待兜底）、虚拟列表 100ms→选项可见 500ms 条件等待、下拉 400ms→等下拉真正关闭（hidden 条件）；翻页 500ms→目标行 2s 条件等待。
- setup-env.sh：mysql 启动后 `sleep 25` → `wait_mysql_ready`（mysqladmin ping 轮询，间隔/超时可注入 MYSQL_READY_POLL_INTERVAL_S/MYSQL_READY_TIMEOUT_S，超时报容器日志命令）；`sleep 2` 删除。
- 唯一保留：agui-stream 幂等用例的 300ms 是**竞态触发器（错峰）不是等待**，加注释说明不可条件化。
- 环境无关：新旋钮全部 env 注入。验证：tsc/bash -n 全绿；残留 sleep 全量 grep 复核（仅剩竞态触发器与既有 15ms DOM 轮询）。

### item 6 env profile 单源化 — `env.ts` / `envfix.py` / `.env.podman` / `.env.e2e.example`
- 统一分层口径（两侧实现同语义）：**进程环境 > E2E_ENV_FILE 覆盖层（可用系统路径分隔符叠多层，后者优先）> E2E_ENV_BASE（默认仓库根 .env.e2e，从 example 复制）> 代码默认值**。
- .env.podman 裁剪为**纯差异覆盖层**（32 行→差异项），与基础文件重复的字段全部删除——消除双副本漂移；机器特定值（Chrome 路径、C:/tmp 日志）移出入库 profile（指南写入 example）。
- env.ts 弃用 dotenv 改为内置分层合并（profile 文件缺失/必填字段缺失报错信息含 base+profile 路径）；package.json 去 dotenv 依赖；README-local/e2e-spec 同步口径。
- 环境无关：路径拼接跨平台（path delimiter/tmpdir）；无任何新增硬编码。
- 验证：合成三层 env 文件功能测试 7 断言全过（后者覆盖层优先/仅 p1 字段生效/p2 覆盖 base/base 独有生效/代码默认兜底/新旋钮默认）；envfix.py 同口径断言全过。

### item 7 构建/验证并行 — `run-verify-parallel.mjs`（npm run verify:parallel）
- 两 lane `Promise.all` 并发：build lane 默认 = **item 1 前置自检 && compose build**（E2E_BUILD_COMPOSE_FILE/E2E_BUILD_SERVICE 注入；未设则该 lane 明示跳过）；test lane 默认 `mvn -B test -Dspotless.skip=true`；E2E_PARALLEL_BUILD_CMD/E2E_PARALLEL_TEST_CMD 可整体覆盖。
- 输出行级分流带 [lane] 前缀 + 各自日志文件；汇总 exit/duration；任一失败整体 exit 1；--dry-run 打印计划不执行。
- 环境无关：命令/目录全参数注入，脚本内无机器路径/端口/镜像源；文件头注明**不得把 e2e 命令配进 test lane**（owner 铁律）。
- 验证：dry-run 通过；合成命令功能测试（并行成功 exit 0 / 单 lane exit 3 → 整体 exit 1）。

### item 8 run-manifest — `run-manifest.mjs`（npm run manifest）
- `begin(--run-id)/stage(--name --phase start|end)/image(--ref)/note/finalize/show`：阶段耗时自动计算；镜像 ID 经引擎查询（podman/docker 注入）；finalize 采集**金样版本**（manifest 摘要+条目指纹/状态）、git HEAD、结束时间。
- manifest 路径 E2E_RUN_MANIFEST_DIR/--dir 注入，默认 test-results/run-manifest/。
- 环境无关：无机器路径；引擎失败软处理（记 null 不炸）。
- 验证：全流程演练（真实 podman 查得镜像 ID；golden 摘要与 item 3 指纹吻合；stage-before-begin 正确 exit 1）。

### item 9 环境无关性整改
说明：协调者提供的 roundc-opt-report.md 文件在保存时被截断（1878B，止于耗时剖面第 1 条），9 条原清单不可读；按**全量代码扫描**枚举修复了全部 12 处实例（超集，含任务点名的 2 处），逐条如下：
1. cleanup-stale.mjs 硬编码 `http://localhost:9080` → 分层配置取 E2E_BASE_URL（进程 env > env 文件），缺失时给用法报错（已功能验证 exit 2）。✔点名项
2. `.env.podman` 内 Windows Chrome 路径 `C:\Program Files\...\chrome.exe` → 从入库 profile 移除（item 6 裁剪），example 注明机器值写本机未入库覆盖层。✔点名项
3. `.env.podman` `E2E_THINK_MOCK_LOG=C:/tmp/...` Windows 路径 → 移除；消费方缺省统一落系统临时目录（见 7/12）。
4. podman-compose.yml 硬编码 bind-mount `C:/Users/1/...` → `${SUPERSONIC_RELEASE_DIR:?}` 强制注入（compose 引用变量清单已校验，文件内零机器路径）；端口 15432/19081 → `${E2E_PG_HOST_PORT:-15432}`/`${E2E_APP_HOST_PORT:-19081}`。
5. webapp-proxy.py `%USERPROFILE%` Windows 展开式默认 → PODMAN_WEBAPP_ROOT > SUPERSONIC_DEPLOY_DIR（与 setup-env.sh 同约定）> `~/Documents` expanduser 跨平台缺省。
6. up.py 写死 `http://localhost:19080` → PODMAN_GATEWAY_URL/PODMAN_GATEWAY_PORT 注入（与 compose 端口注入口径一致）。
7. log_proxy.py 缺省日志 `C:/tmp/...` → `tempfile.gettempdir()`；端口/上游/改写模型名 → E2E_LOG_PROXY_PORT/E2E_LOG_PROXY_UPSTREAM/E2E_LOG_PROXY_FALLBACK_MODEL。
8. pull-images.bat 镜像 ref 写死 → SUPERSONIC_IMAGE/SUPERSONIC_WEBAPP_IMAGE 可覆盖（缺省官方镜像）。
9. run-proxy-detached.bat 端口写死 → E2E_LOG_PROXY_PORT（缺省 18081）。
10. setup-env.sh lsof（POSIX 专属）→ bash `/dev/tcp` 探活（Git Bash 亦可）；mock 端口 18081/18001 → E2E_OPENAI_MOCK_PORT/E2E_S2SQL_MOCK_PORT；/tmp 日志 → RUN_LOG_DIR(${TMPDIR:-/tmp} 可注入)；DEPLOY_DIR 维持既有 SUPERSONIC_DEPLOY_DIR 注入。
11. thinking-levels.spec.ts afterAll `process.env.E2E_BASE_URL || "http://localhost:9080"`（绕过分层配置）→ `env.baseUrl`；chat-history.spec.ts 三处 `/tmp/*.png` 截图 → `testInfo.outputPath`（跨平台+随报告归档）；env.ts mock 日志缺省 `/tmp/...` → `os.tmpdir()`（与 log_proxy.py 同名对齐，双端读写一致）。
12. build_join_fixtures.py/build_local_fixtures.py `--base` 无环境回落 → `os.environ.get("E2E_BASE_URL", ...)`（与 build_all_fixtures.py 对齐）；build_all_fixtures.py 的 %USERPROFILE% glob → SUPERSONIC_DEPLOY_DIR 优先 + expanduser 跨平台。

## 验证汇总（全部非 e2e）
- tsc --noEmit（npm install 后）：唯一错误 `e2e/support/agui.ts` 经 origin/dev 原树对照确认**既有**（@ag-ui/client 嵌套 rxjs 版本重复，npm 安装策略产物；pnpm lockfile 下消失）——非本次引入。
- golden 校验器 15/15；parallel runner dry-run+合成成功/失败分支；manifest 全流程演练；preflight 真实上下文 6/6 + 坏上下文负路径；cleanup-stale 缺配置负路径；bash -n；py_compile×7；node --check×5。
- 分层 env 加载合成三层功能测试（env.ts 编译版 + envfix.py）全部断言通过。

## 遗留与交接
- e2e 实际执行验收由 Round C 终验 worker 在其栈上进行；本分支只交付代码+单测/dry-run 证据。
- `.env.podman` 语义变化（覆盖层，需仓库根 .env.e2e 作 base）已在文件头/README-local/e2e-spec 注明——owner 机器已有 .env.e2e，行为兼容。
- 一次评审注意点：run-verify-parallel.mjs 文件头已声明不得把 e2e 配入 test lane（铁律）。
- 复审修复后遗留：§5-6 双轨镜像构建并行显式延后（见上）；其余复审项全部修复完毕，请求复审。
