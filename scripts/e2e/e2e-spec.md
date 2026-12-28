# ChatBI E2E 验收规范（@playwright/test 标准形态，issue #39）

> 主路径：`scripts/e2e` 内 `npx playwright test`（或 `npm run test:e2e`）：登录 → 新对话 → Q1 → Q2 → 折线图，断言与截图全自动，任一失败退出码非 0。
> 本文档同时保留人工浏览器走查清单，作为自动化不可用时的兜底（例如只剩无头浏览器受限的环境）。

## 1. 目录与运行（scripts/e2e）

```
scripts/e2e/
├── package.json          # @playwright/test + typescript；scripts: test:e2e / test:e2e:ui / test:e2e:debug / test:e2e:report
├── playwright.config.ts  # testDir ./e2e；use.baseURL 读 .env.e2e；chromium 单浏览器；trace on-first-retry；无 webServer
├── global-setup.ts       # 探测 E2E_BASE_URL 可达，不可达直接报错
├── tsconfig.json
└── e2e/
    ├── auth.setup.ts     # setup 项目：登录 admin，登录态存 e2e/.auth/state.json（gitignore）
    ├── chatbi.spec.ts    # chromium 项目：新对话 → Q1 → Q2（serial，共用一个页面）
    └── support/
        ├── env.ts        # .env.e2e 加载与必填校验（config / global-setup / 用例共用）
        └── chatbi.ts     # 页面动作：login / openChatPage / startNewConversation / askQuestion / waitForAnswerCard / screenshot
```

首次使用：

```bash
cd scripts/e2e
npm install
npx playwright install chromium      # 仅当未设置 E2E_CHROME_PATH 时需要
npm run test:e2e                     # 等同 npx playwright test
```

| 命令 | 用途 |
| --- | --- |
| `npm run test:e2e` | 无头跑全部用例；list + HTML 报告（`playwright-report/`，失败时自动打开） |
| `npm run test:e2e:ui` | Playwright UI 模式：逐条运行、看每步定位与截图 |
| `npm run test:e2e:debug` | Playwright Inspector，默认有头，可断点单步 |
| `npm run test:e2e:report` | 重新打开上一次的 HTML 报告 |
| `npx playwright test --project=chromium` | 跳过 setup 项目复用已有登录态（`e2e/.auth/state.json`） |
| `npm run typecheck` | `tsc --noEmit` |

产物：`test-results/<项目>/<用例>/` 下的关键状态截图（`01-after-login.png`、`02-empty-chat.png`、`03-q1-answer.png`、`04-q2-answer.png`）、结果行 `q1-rows.json` / `q2-rows.json`，失败用例自动附 screenshot / trace；`test-results/`、`playwright-report/`、`e2e/.auth/` 均不入库。

## 2. 前置条件

| 检查项 | 自动化行为 | 人工走查口径 |
| --- | --- | --- |
| `.env.e2e` 存在且字段齐全 | `e2e/support/env.ts` 在加载配置时校验 7 个必填字段，缺一即报错 | 对照 `.env.e2e.example` 核对 |
| 实例可达 | `global-setup.ts` fetch 探活 `E2E_BASE_URL`（200/3xx 视为可达） | 浏览器打开 `E2E_BASE_URL` 能出登录页 |
| LLM 网关 | 读 `.env.e2e`（`E2E_LLM_*`，实例侧配置，E2E 不直连） | 实例 chat model 已绑定 magpie 网关（agentId=5 可答问题） |
| 浏览器 | `E2E_CHROME_PATH` 指定或 playwright 自带 chromium | 用本机 Chrome |

`.env.e2e` 字段说明（模板 `.env.e2e.example`；进程环境变量优先于文件，`E2E_ENV_FILE` 可指定其它路径）：

- `E2E_BASE_URL`：目标 supersonic 实例地址（如 `http://localhost:9080`），实例须已启动（配置不含 webServer）。
- `E2E_ADMIN_USER` / `E2E_ADMIN_PASSWORD`：登录账号（admin/123456），`auth.setup.ts` 走真实登录表单。
- `E2E_AGENT_ID`：走查目标助理 id（默认 5 = winbuddy 助理）。
- `E2E_LLM_BASE_URL` / `E2E_LLM_API_KEY` / `E2E_LLM_MODEL`：实例侧 LLM 配置（magpie 网关），起实例/绑模型时使用；E2E 不直连，但与集成测试共用本文件，缺失视为配置不完整。
- `E2E_CHROME_PATH`：可选，Chrome/Chromium 可执行文件路径，作为 `launchOptions.executablePath`；留空用 playwright 自带 chromium。
- `E2E_Q1_USER` / `E2E_Q1_MIN_COUNT`：Q1 断言口径（默认 233151 / ≥410，数据增长只会更大）。

## 3. 用例与断言（e2e/chatbi.spec.ts）

1. **登录**（`auth.setup.ts`，setup 项目）：打开 `E2E_BASE_URL`，填用户名/密码，点「登录」；断言登录框消失且 URL 离开登录页。截图 `01-after-login.png`，登录态写入 `storageState` 供后续复用。
2. **新对话**：打开 `/webapp/chat/?agentId=<E2E_AGENT_ID>`，等输入框（`#chatInput`）就绪，断言 URL 带 agentId，点「新对话」，断言出现助理欢迎语（空会话）。截图 `02-empty-chat.png`。
3. **Q1「哪位用户的消息最多？」**：发送后等待 `/api/chat/query/parse` 与 `/api/chat/query/execute`。断言：候选数 = 1（单候选直接执行）；`queryState=SUCCESS`；结果行 > 0 且命中用户 `E2E_Q1_USER`；该用户计数 ≥ `E2E_Q1_MIN_COUNT`；DOM 渲染出该用户。结果行落盘 `q1-rows.json`，截图 `03-q1-answer.png`。
   已知非确定性：LLM 偶发把本问解析成明细模式（queryType=DETAIL，结果只有用户列、没有计数），此时断言失败并在消息里给出结果列与 queryType；配置 `retries: 1`（CI 为 2）重试一次并记 trace，重试才通过的标为 flaky。
4. **Q2「最近7天每天有多少会话？」**：断言：`queryState=SUCCESS`；按天聚合生效（结果 ≥2 行，每行含 `20xx-xx-xx` 日期且计数 >0，不再是原始时间戳明细）；折线图渲染（`canvas` 可见、图表类型显示「折线图」）；图表形态为「日期在 X 轴、单指标单系列、无图例」——从 React Fiber 里的 useRef 读 ECharts `getOption()`（`readEChartsOption`），断言 `series` 恰 1 条、`xAxis[0].data` ≥2 个且全是日期、无图例（#36 回归：修复前日期被透视成系列、图例=日期、X 轴坍缩单点）。行数据附加为 `q2-rows.json`，图表形态附加为 `q2-chart-option.json`，截图 `04-q2-answer.png`。
5. **执行方式**：三条用例 `serial`，共用同一页面；任一环失败后续跳过。整次运行退出码非 0 即不通过。

## 4. 多候选卡片验收（人工补充项）

Q1/Q2 为单候选直执行（用例已断言候选数 = 1）；多候选卡片渲染路径（#27 修复）的验收口径：

- 用模糊探针（如「消息统计」）触发多候选时，页面应渲染候选卡片（不再静默）；
- 卡片显示候选的数据集/指标/维度；点选候选后执行出答案卡；
- 若 Q1/Q2 偶发返回多候选，自动化会以「候选数 = 1」断言失败并附截图，按本节人工核对候选卡后重跑。

## 5. 验收判定

- **自动化**：`npm run test:e2e` 退出码 0（setup 1 条 + chromium 3 条全部通过），`test-results/` 下 4 张关键截图齐全、`q2-rows.json` 行数 ≥2 → 通过。
- **人工兜底**：按第 3 节逐项核对，截图命名与用例一致，多候选按第 4 节补充。
- 已知非验收项（记录即可）：表头列名带下划线原样显示；意图解析「下钻维度」重复截断（#30 已修重复，文案展示另有小瑕疵）。

## 6. 思考强度 E2E（owner 口径，浏览器级 + HTTP 级）

思考强度（reasoning effort）功能的两条自动化链路，均在浏览器级用真实页面操作完成，
HTTP 级走实例 REST。目标实例地址用 `E2E_BASE_URL` 指定（默认 `http://localhost:9080`，
指向独立 dev 部署时设为 `http://localhost:9081`）。

### 前置

1. 目标实例已启动且 `admin/123456` 可登录；
2. 宿主机已启动两个自建 mock（**脚本随仓库提供** `scripts/e2e/fixtures/`，不再依赖部署目录副本；
   实例容器经 `host.docker.internal:<port>` 访问；历史地址 `172.18.0.1:<port>` 在
   容器网络重建后不可达，勿再使用）：
   - `python3 scripts/e2e/fixtures/openai_mock.py 18081`（返回普通对话内容，
     请求体日志（系统临时目录下 `openai_mock_requests.log`，路径可用 E2E_THINK_MOCK_LOG 覆盖；off 档注入 `"reasoning_effort": "<absent>"` 标记），
     供 reasoning_effort 断言）；
   - `python3 scripts/e2e/fixtures/s2sql_mock.py 18001`（golden 精样回放版 mock：优先按
     `fixtures/golden/llm-golden.json` 问法逐字段回放 S2SQL 与 REWRITE_MULTI_TURN 多轮改写
     （恒等透传/非透传两种模式），未覆盖问法退关键词兜底，零真实 LLM；
     请求体日志（系统临时目录下 `s2sql_mock.py_requests.log`，路径可用 E2E_S2SQL_MOCK_LOG 覆盖，
     HTTP 主链路与 join 探测助理用它）；
   - 两个 mock 可用 `scripts/e2e/setup-env.sh mocks` 一键启动；
3. join 探测夹具（「E2E join 探测数据集」+ 助理 6「E2E join 探测助手」+ 模型
   `e2e-s2sql-mock`，夹具模型在独立数据源 `e2e-join-mysql`＝容器 `supersonic-e2e-mysql`）
   **及艺人语义夹具（「E2E 艺人信息数据集」，维度「艺人」+指标「粉丝数」，表 `e2e_artist`）**
   幂等重建：`scripts/e2e/setup-env.sh fixtures`（详见下文「夹具与环境」一节）。
   艺人夹具是思考强度透传问答（「艺人的粉丝数是多少」）的前提绑定：助理只有绑定含艺人语义的
   数据集，schema 映射才会产生候选、解析链路才会发起 LLM 调用被 openai_mock 拦截
   （Round C 复盘缺口 #1：绑定缺艺人语义的数据集时映射零命中不发请求 → mock 日志零事件 → 300s 空轮询）。

### 浏览器级（Playwright）

```bash
cd scripts/e2e
npx playwright test --project=chromium e2e/thinking-levels.spec.ts
```

7 条 serial 用例：① 准备（辅助模型：乱序候选落库回显按固定顺序排序、候选为空模型）；
② 大模型管理——候选思考强度为固定有序下拉多选（off→minimal→low→medium→high→xhigh→max），
不可输入自定义（搜 ultra 无自定义项、回车不产生标签），勾选 minimal/high/xhigh 后
「连接测试」不报 JSON parse error、「保存」成功，列表列回显 `minimal、high、xhigh`，
重新编辑回显一致；③ 助理管理——大模型配置选模型后出现「思考强度」单选下拉，
选项 = 该模型勾选的候选且顺序一致，选 xhigh 保存重开回显 xhigh，切换候选不同的模型
选项随之变化且已选值重置，候选为空的模型不显示该下拉；④–⑥ 对话透传——
用该助理发起问答，断言 mock 收到的解析请求 `reasoning_effort` 分别为 xhigh / off（不出现）/ max；
（串行组失败重试时会整组重跑，模型/助理一律按名称前缀反查，不跨用例共享常量。）

### HTTP 级主链路

```bash
E2E_BASE_URL=http://localhost:9081 node scripts/e2e/http-main-chain.mjs
```

登录 → 大模型管理（乱序候选排序回显、非法候选 400、连接测试）→ 助理管理（S2SQL_PARSER
绑模型 + thinkingLevel=xhigh 落库回显）→ 问答出数（parse + execute，queryState=SUCCESS
且有结果行）→ 透传断言（mock 请求体 reasoning_effort=xhigh / off 不出现 / max），共 21 项断言。

### 产物

关键截图在 `scripts/e2e/test-results/thinking-levels/`；mock 请求日志在
系统临时目录下的 `openai_mock_requests.log`、`s2sql_mock_requests.log`（路径可 env 覆盖；断言依据）。
测试数据（前缀 `e2e-think-` 的模型/助理）由 afterAll 兜底清理。

### E2E 专用账号与数据清理

- 所有 e2e（playwright 登录、http-main-chain.mjs、mock 模型/助理夹具）一律使用专用账号
  `E2E_USER`/`E2E_PASSWORD`（默认 e2e_bot/123456，见 `.env.e2e.example`）；账号不存在时
  各入口会通过 `/api/auth/user/register` 幂等自动创建（见 `e2e/support/account.ts`）。
  admin 留给人工测试，e2e 不改动 admin 的密码与 demo 助理/模型配置。
- e2e 造的数据统一用 `E2E`/`e2e-` 前缀命名（模型 e2e-think-*、助理 E2E 主链路助理 等）。
  thinking-levels.spec 的 afterAll 会兜底删除本次创建的前缀对象；chatbi/agui 用的
  「E2E 主链路助理」为共享夹具，保留供重复运行，如需彻底清理可手工删除该助理与
  `e2e-s2sql-mock` 模型（均不影响 demo 数据）。

## 7. 夹具与环境恢复（实例重建后必读）

实例镜像/容器重建后，以下夹具不会自动恢复，需按本节重建（幂等脚本已固化，#71 后续）。

### 7.1 宿主机地址与 mock

- 实例容器访问宿主机 mock 必须用 `host.docker.internal:<port>`；历史地址
  `172.18.0.1:<port>` 依赖旧容器网段（172.18.x），网络重建后 SYN 被静默丢弃、
  连接挂满超时（表现为「连接测试」15s 无 toast、拨测按钮一直 loading）。
- mock 脚本在本机 `~/Documents/workspace/supersonic_deploy/`（旧名 `~/supersonic-deploy`）：
  `openai_mock.py`（18081，thinking-levels 用；off 档在日志注入 `"reasoning_effort": "<absent>"`
  供 `readEffortsAfter` 区分）、`s2sql_mock.py`（18001，按问题关键词返回可出数的 S2SQL）。启动：
  `scripts/e2e/setup-env.sh mocks`。
- `.env.e2e` 需要补：`E2E_THINK_MOCK_BASE_URL=http://host.docker.internal:18081/v1`、
  `E2E_S2SQL_MOCK_BASE_URL=http://host.docker.internal:18001/v1`、`E2E_AG_UI_AGENT_ID=6`。

### 7.2 join 探测夹具（agent 6 + join 数据集 + mock 模型）

- 数据源 `e2e-join-mysql`（数据库 id 见实例）＝独立容器 `supersonic-e2e-mysql`（mysql:8，
  挂在实例 compose 网络上，库 `e2e_join`，表 e2e_join_company/e2e_join_probe/e2e_join_isolated）。
  不能与 winbuddy 数据集（toistai MySQL）混在一个数据集里：语义引擎按数据集第一个模型的
  库选方言/连接，跨库混绑会把 join 查询发到 toistai（报 Table doesn't exist）或把 MySQL
  方言（反引号别名）发给 postgres，表现为 execute SUCCESS 但 0 行。
- 模型：E2E join company（维度 公司名称）/E2E join probe（指标 探测金额 SUM(probe_amount)）/
  E2E join isolated（维度 备注，故意不建 join 关系：Q3 图守卫回归的孤立模型）。
- 数据集「E2E join 探测数据集」＝上述 3 个模型；助理 6「E2E join 探测助手」绑该数据集 +
  chat model `e2e-s2sql-mock`（baseUrl = s2sql_mock）。agui-stream.spec、chatbi Q3、
  ChatStreamAgUiConformanceIT（默认 agentId=6）都用它；不要把 join 字段题目发到
  agentId=5（winbuddy 助理）。
- 幂等重建：`scripts/e2e/setup-env.sh fixtures`（内部调 `fixtures/build_join_fixtures.py`，
  管理员 token 走登录接口；表结构与数据见脚本内 SQL）。

### 7.3 已知产品边界（环境无法绕过，记录备查）

- 多数据集助理的 LLM 解析轮只会跟随映射 top-1 候选所属的数据集生成 SQL；其余数据集的
  候选被丢弃。因此 Q3 类跨数据集问题必须由绑定了对应数据集的专用助理承接。
- 助理 `enableFeedback=1` 且产生多个候选时，解析结果不落库，流式自动执行 top-1 会因
  找不到 parseInfo 而 500（NPE）。e2e 依赖的助理一律 `enableFeedback=0`
  （winbuddy 助理历史上被人工建模时改为 1，已改回 0）。

## 8. 金样库与 LLM 回放验收（owner 决议 2026-12-26：验收不再调真实大模型）

### 8.1 金样库与 manifest（item 3：llm/golden 两套格式归并）

金样统一在 `fixtures/golden/manifest.json` 登记管理，每条金样 = 指纹+全文+元数据三元组：

- `kind=llm-golden`：LLM 真实返回精样（`llm-golden.json`，extract_golden.java 提取、
  s2sql_mock.py 回放、golden-replay.spec.ts 逐字段校验）；
- `kind=llm-fingerprint`：fixtures/llm/ 指纹金样（场景 key + 归一 prompt 指纹，
  S2_E2E_LLM_MODE=replay 时在 ModelProvider 边界拦截；缺口 #4 起全部 20 份登记入册，
  含缺口 #3 新增的 5 份调用点种子）；
- `kind=agui-sse`：AG-UI SSE 全事件流金样（事件序契约固化物）。新事件序金样：
  `sse/dump-stream-c1.sse`（CSV 导出问法，38 事件）、`sse/dump-stream-1.sse`
  （agui-stream/transition 标准问法「各公司名称的探测金额是多少」，39 事件）、
  `sse/dump-stream-sv2.sse`（解析失败 RUN_ERROR 错误路径，5 事件）——均含
  REASONING_* 思考块；事件序漂移的旧抓样（`agui-stream-sample-sse*.txt`）标记
  `status=retired` 并写 retiredReason/supersededBy，不删除（考古用）。

入库/换样流程：改了金样全文 → 同步更新 manifest 指纹（sha256，换行归一 LF）→
`npm run golden:validate`（即 validate-golden-manifest.mjs，纯文件系统校验：指纹一致性、
结构完整性、active 金样不得含 host/端口/协议串、retired 条目必须有淘汰原因）全绿后才可合入。

### 8.2 后端 LLM 客户端边界（ModelProvider）live / record / replay 三模式

配置项 `s2.e2e.llm.mode`（默认 live；环境变量 `S2_E2E_LLM_MODE`、spring profile 均可覆盖）：

- **replay 验收**：实例以 replay 模式启动（`S2_E2E_LLM_MODE=replay` +
  `S2_E2E_LLM_FIXTURES_DIR=<金样目录>`），金样在 `fixtures/llm/`（种子 7 场景见
  `fixtures/llm/README.md` §4）；用例请求建议携带 `X-E2E-Scenario: <场景名>` 场景 key，
  缺省按归一化 prompt 指纹匹配；未命中快速失败并在异常里报出缺失场景/指纹，不会回源真实大模型。
- **record 补录**：金样缺失时实例以 record 模式跑一轮（请求带 `X-E2E-Scenario`），
  请求/响应对（含流式分片）自动落盘并脱敏，随后随仓库提交转 replay。
- 金样清单、未覆盖场景清单、单测守护详见 `fixtures/llm/README.md`。

### 8.3 thinking-status-transition 用例的 LLM 边界（Round C 复盘缺口 #2：零真实网关）

thinking-status-transition 浏览器用例（「思考中」状态透传，thinking-token-stream/agui-think-card
线自带，本分支仅负责其 LLM 边界夹具）的解析入口为 join 探测助理（`E2E_AG_UI_AGENT_ID`，默认
agent 6「E2E join 探测助手」）。Round C 实测其绑 magpie 真实网关时首块静默间隙导致用例
flaky（retry 才绿）。两条夹具脚本均已确保该入口脱离真实网关：

- `build_join_fixtures.py`（容器拓扑）：agent 6 S2SQL 绑 `e2e-s2sql-mock`
  （`E2E_S2SQL_MOCK_BASE_URL`，约定 18001，golden 回放版 mock）；
- `build_local_fixtures.py`（本机原生拓扑）：同上（原误绑 magpie id=2，已改绑 mock 模型）。

标准问法「各公司名称的探测金额是多少」的金样双层在位：`golden/llm-golden.json`（python mock
按问法逐字段回放，首块即达、无静默间隙）+ `fixtures/llm/rec-各公司名称的探测金额是多少.json`
（ModelProvider 边界指纹金样，S2_E2E_LLM_MODE=replay 时拦截）。
