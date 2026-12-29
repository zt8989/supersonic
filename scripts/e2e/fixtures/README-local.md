# E2E 环境工具（环境参数化：本机部署 / podman 1:1 双 profile，LLM 全走 magpie:3425）

## 环境差异收敛点
| 参数 | 本机 profile (.env.e2e) | podman profile (.env.podman) |
|---|---|---|
| E2E_BASE_URL | http://localhost:9080 | http://localhost:19080 |
| FIXTURE_DB_URL (host 侧 JDBC) | 127.0.0.1:5432/postgres (postgres) | 127.0.0.1:15432/postgres (supersonic_user) |
| DATASOURCE_JDBC_URL (实例侧视角) | 127.0.0.1:5432 | supersonic_postgres:5432 |
| LLM_BASE_URL_INSTANCE (实例侧视角) | http://127.0.0.1:3425/v1 | http://host.docker.internal:3425/v1 |
| E2E_THINK_MOCK_BASE_URL | http://127.0.0.1:18081/v1 | http://host.docker.internal:18081/v1 |

profile 切换（分层加载，单一来源）：基础文件 `.env.e2e`（从仓库根 .env.e2e.example 复制）为单一来源，
profile 只写差异：环境变量 `E2E_ENV_FILE=<profile 覆盖层路径>`（env.ts / envfix.py / 两个 .java 都认；
可用系统路径分隔符叠加多层，后者优先；与机器相关的值写本机未入库覆盖层）。

## 文件
- `envfix.py`                —— .env 加载器（进程环境 > env 文件 > 本机默认值）
- `make_fixture_tables.java` —— 目标 DB 建表+灌数据（winbuddy Q1/Q2 数据 + join 三表），幂等
- `build_profile_fixtures.py`—— 全流程编排：建表 → 实例数据源 → LLM chat model（按名发现/对齐配置）
                               → winbuddy 模型/数据集/助理5 → join 模型/数据集/助理6 → 可见性授权
- `grant_model_vis.java`     —— 按名称前缀授权夹具模型（admin 空 → 非管理员丢指标列，Q1 0 行根因）
- `build_oracle_intake_fixture.py` —— 幂等注册「进件」业务数据源（容器 Oracle 真库）+ join 模型
                               + 进件数据集（前置：docker/oracle-free 栈已就绪，见其 README）
- `s2sql_mock.py`            —— golden 精样回放版 mock LLM（读 golden/llm-golden.json 逐字段回放
                               thinking/SQL，多候选按调用次序轮替；无 golden 匹配退关键词兜底）。
                               另回放 REWRITE_MULTI_TURN 多轮改写调用点（golden rewrites 段）：
                               dev 指令形态从 #Current Question: 提取当前问题，夹具 {{current_question}}
                               形态整条 user 消息即问题；mode=identity 恒等透传、mode=rewrite 非透传改写（改写文
                               必须命中 questions 金样）；未命中恒等透传兜底（绝不回显指令文本污染 queryText），
                               多轮场景零真实 LLM 可跑
- `extract_golden.java`      —— LLM golden 精样提取（FIXTURE_DB_* 环境变量，从 s2_chat_parse/
                               s2_chat_node 提取 thinking/SQL 三段/候选/解析结果，生成
                               golden/llm-golden.json，环境无关不含 host/端口）
- `align_instance_db_config.java` —— 共享夹具库实例侧配置对齐（demo 数据源 JDBC url + embedding store
                               base.url/port 按 DATASOURCE_JDBC_URL 参数改写，幂等；同一夹具库在
                               容器/原生部署间切换无需手工 UPDATE，accept-pr79 报告 §三.1）
- `log_proxy.py`             —— 18081 纯透传日志代理：转发上游（E2E_LOG_PROXY_UPSTREAM，默认 3425）、
                               改写 e2e-* 模型名、紧凑单行记录请求体（透传断言用）
- `podman/podman-compose.yml`+`compose.env`+`up.py` —— podman 1:1 栈（webapp 19080、pg 15432）
- `run-e2e-podman.bat`       —— podman profile 全量 E2E（E2E_ENV_FILE 已注入）

## 本机 profile 复现
```bash
cd scripts/e2e/fixtures
python build_profile_fixtures.py            # 全流程（幂等，默认本机 profile）
python log_proxy.py &                       # 或 run-proxy-detached.bat 脱机拉起
cd .. && npm run test:e2e
```

## podman profile 复现
```bash
python fixtures/podman/up.py                          # 拉栈 + 等 19080 就绪（首跑拉镜像较久）
# 确认 log_proxy 已在宿主机 18081 运行
set E2E_ENV_FILE=<仓库绝对路径>\scripts\e2e\fixtures\.env.podman   # 叠加于仓库根 .env.e2e 之上
python fixtures/build_profile_fixtures.py --base http://localhost:19080
run-e2e-podman.bat                                    # 全量 E2E（BASE_URL=19080）
```

## 已知关键点（环境无关的坑，改环境必看）
1. 夹具模型 admin 列为空 → 非管理员语义校验丢指标列（Q1 SUCCESS 但 0 行）—— grant_model_vis 必跑
   （2026-12-26 修复：viewer/admin 为空串/'null'/空数组 [] 时旧追加逻辑会写出 [,"e2e_bot"] 坏 JSON
   → getAgents 500 全套浏览器用例挂；现在空数组同样按空列写入完整数组、历史坏形态自愈，
   授权后对三表两列做 ::jsonb 强转回归检查，非法 JSON 直接失败）
2. 实例 chat-server jar 必须包含 d799aac（单指标+下钻维度表格形态），否则 Q1 用户值不进 DOM
   —— podman 官方镜像若过旧，需挂载/重建镜像
3. agent 保存后菜单「助理管理」在 /agent 页渲染为 menuitem（无 link role）—— 已兼容
4. openDropdown 已排除 slide-up-leave 幽灵节点并等选项挂载（切模型重渲染会瞬间关闭下拉）
5. 思考强度 off 档断言依赖日志无 reasoning_effort → "<absent>" 映射（thinking.ts 已修）
6. langchain4j 请求体为宽间距 JSON，log_proxy 落盘前统一紧凑化
