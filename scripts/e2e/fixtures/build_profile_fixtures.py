#!/usr/bin/env python3
"""本机/容器通用 E2E 夹具构建（环境参数化版，替代 build_local_fixtures.py 的硬编码）。

所有环境差异收敛到 env（见 envfix.py），默认值 = 本机部署 profile；
podman 1:1 profile：E2E_ENV_FILE=scripts/e2e/fixtures/.env.podman。

前置：make_local_tables.java 已在目标 DB 执行（本脚本会自动调用）。
产出：数据源、winbuddy 模型/数据集/助理5、join 三模型/数据集/助理6（S2SQL 绑环境指定的 LLM chat model）。
"""
import argparse, json, os, subprocess, sys, urllib.request, urllib.error

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from envfix import get_cfg

CFG = get_cfg()

parser = argparse.ArgumentParser()
parser.add_argument("--base", default=os.environ.get("E2E_BASE_URL", "http://localhost:9080"))
args = parser.parse_args()
BASE = args.base.rstrip("/")

USER = os.environ.get("E2E_ADMIN_USER", "admin")
PASSWORD = os.environ.get("E2E_ADMIN_PASSWORD", "123456")
PASSWORD_CIPHER = "e6+jQ26AESREiBBuKM1u1A=="
if PASSWORD != "123456":
    raise SystemExit("本脚本仅支持 E2E_ADMIN_PASSWORD=123456（密文常量口径，见 account.ts）")

CHAT_MODEL_NAME = CFG["CHAT_MODEL_NAME"]
LLM_BASE_URL = CFG["LLM_BASE_URL_INSTANCE"]
LLM_API_KEY = CFG["LLM_API_KEY"]
LLM_MODEL_NAME = CFG["LLM_MODEL_NAME"]


def http(method, path, body=None, token=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(BASE + path, method=method, headers=headers,
                                 data=json.dumps(body).encode() if body is not None else None)
    try:
        return json.loads(urllib.request.urlopen(req, timeout=120).read())
    except urllib.error.HTTPError as e:
        return json.loads(e.read())


login = http("POST", "/api/auth/user/login", {"name": USER, "password": PASSWORD_CIPHER})
assert login.get("code") == 200, f"登录失败: {login}"
TOKEN = login["data"]


def call(method, path, body=None):
    r = http(method, path, body, TOKEN)
    if r.get("code") not in (200, None):
        print(f"  !! {method} {path} -> code={r.get('code')} msg={str(r.get('msg'))[:100]}")
    return r


def find(lst, **kw):
    for item in lst or []:
        if all(item.get(k) == v for k, v in kw.items()):
            return item
    return None


# ---- 步骤 1：目标 DB 建表+灌数据（host 侧 JDBC，环境参数驱动） ----
print(f"== 目标 DB: {CFG['FIXTURE_DB_URL']} (user={CFG['FIXTURE_DB_USER']})")
env = dict(os.environ)
env.update({
    "FIXTURE_DB_URL": CFG["FIXTURE_DB_URL"],
    "FIXTURE_DB_USER": CFG["FIXTURE_DB_USER"],
    "FIXTURE_DB_PASSWORD": CFG["FIXTURE_DB_PASSWORD"],
})
here = os.path.dirname(os.path.abspath(__file__))


def resolve_pg_jar() -> str:
    """定位 postgresql JDBC 驱动：PG_JDBC_JAR 环境变量优先；否则按常见部署目录 glob 兜底
    （本机部署 ~/s2-accept79|s2-native/lib、容器部署解包目录 supersonic-standalone*/lib），环境无关。"""
    override = os.environ.get("PG_JDBC_JAR")
    if override and os.path.isfile(override):
        return override
    import glob
    patterns = [
        os.path.expanduser("~/s2-*/lib/postgresql-*.jar"),
        os.path.expanduser("~/supersonic-deploy/supersonic-standalone*/lib/postgresql-*.jar"),
        # 环境无关（item 9）：SUPERSONIC_DEPLOY_DIR 优先（与 setup-env.sh/webapp-proxy.py 同一约定），
        # 再退 ~/Documents 部署目录约定（expanduser 跨平台，不再用 %USERPROFILE% Windows 展开式）
        os.path.join(os.environ.get("SUPERSONIC_DEPLOY_DIR", os.path.expanduser(
            os.path.join("~", "Documents", "workspace", "supersonic_deploy"))),
            "release", "supersonic-standalone-1.0.0-SNAPSHOT", "lib", "postgresql-*.jar"),
    ]
    for pat in patterns:
        hits = sorted(glob.glob(pat))
        if hits:
            return hits[-1]
    raise SystemExit("找不到 postgresql JDBC 驱动：请设置 PG_JDBC_JAR 指向 lib/postgresql-*.jar")


pg_jar = resolve_pg_jar()
subprocess.run(
    ["java", "-cp", os.pathsep.join([os.path.join(here, 'make_fixture_tables.java'), pg_jar]),
     os.path.join(here, "make_fixture_tables.java")],
    check=True, env=env,
)

# ---- 步骤 2：实例数据源（实例侧视角 JDBC，环境参数驱动） ----
dbs = call("GET", "/api/semantic/database/getDatabaseList")
ds_url = CFG["DATASOURCE_JDBC_URL"]
db = find([d for d in (dbs.get("data") or [])
           if d.get("type") == "POSTGRESQL" and ds_url in (d.get("url") or "")])
if not db:
    r = call("POST", "/api/semantic/database/createOrUpdateDatabase", {
        "name": CFG["DATASOURCE_NAME"],
        "description": f"e2e 夹具数据库（winbuddy + join 探测表，profile={os.path.basename(CFG['_env_file'])}）",
        "type": "POSTGRESQL",
        "url": ds_url,
        "username": CFG["FIXTURE_DB_USER"], "password": CFG["FIXTURE_DB_PASSWORD"],
        "admins": ["admin"], "viewers": ["admin"],
    })
    db = r.get("data") or {}
    if not db.get("id"):
        db = find([d for d in (call("GET", "/api/semantic/database/getDatabaseList").get("data") or [])
                   if d.get("type") == "POSTGRESQL" and ds_url in (d.get("url") or "")]) or {}
DB_ID = db.get("id")
print("datasource:", CFG["DATASOURCE_NAME"], "id:", DB_ID)
assert DB_ID, f"未能定位/创建数据源（DATASOURCE_JDBC_URL={ds_url}）"


# ---- 步骤 3：LLM chat model（按 CHAT_MODEL_NAME 发现；baseUrl/key/model 对齐环境参数） ----
def ensure_llm_chat_model():
    models = call("GET", "/api/chat/model/getModelList")["data"] or []
    model = find(models, name=CHAT_MODEL_NAME)
    want_config = {"provider": "OPEN_AI", "baseUrl": LLM_BASE_URL, "apiKey": LLM_API_KEY,
                   "modelName": LLM_MODEL_NAME, "temperature": 0, "timeOut": 60}
    if not model:
        call("POST", "/api/chat/model", {"name": CHAT_MODEL_NAME, "config": want_config})
        models = call("GET", "/api/chat/model/getModelList")["data"] or []
        model = find(models, name=CHAT_MODEL_NAME)
    else:
        cur = model.get("config") or {}
        if (cur.get("baseUrl") != LLM_BASE_URL or cur.get("modelName") != LLM_MODEL_NAME):
            merged = dict(cur)
            merged.update({"baseUrl": LLM_BASE_URL, "apiKey": LLM_API_KEY, "modelName": LLM_MODEL_NAME})
            model["config"] = merged
            call("PUT", "/api/chat/model", model)
            print(f"  chat model {CHAT_MODEL_NAME} 配置已对齐环境参数")
    print("LLM chat model:", CHAT_MODEL_NAME, "id:", model["id"])
    return model["id"]


CHAT_MODEL_ID = ensure_llm_chat_model()


def list_all_models():
    out = []
    for dom in ("1", "2", "3", "4", "5"):
        out.extend(call("GET", f"/api/semantic/model/getModelList/{dom}").get("data") or [])
    return out


def ensure_model(name, bizname, table, dim_renames, measures=None, drop_dims=(), dim_extras=None,
                 require_dims=()):
    model = find(list_all_models(), name=name)
    if not model:
        r = call("POST", f"/api/semantic/datasourceMetadata/{DB_ID}/model", {
            "name": name, "bizName": bizname, "description": "e2e 夹具模型",
            "domainId": 1, "table": table})
        model = r.get("data") or {}
        if not model.get("id"):
            model = find(list_all_models(), name=name) or {}
    mid = model["id"]
    detail = (call("GET", f"/api/semantic/model/getModel/{mid}")["data"] or {}).get("modelDetail") or {}
    dims = detail.get("dimensions") or []
    for dim in dims:
        if dim.get("bizName") in dim_renames:
            dim["name"] = dim_renames[dim["bizName"]]
            dim["description"] = dim_renames[dim["bizName"]]
        for k, v in (dim_extras or {}).get(dim.get("bizName"), {}).items():
            dim[k] = v
    if drop_dims:
        detail["dimensions"] = [d for d in dims if d.get("bizName") not in drop_dims]
    if measures:
        detail["measures"] = [{
            "name": m["name"], "bizName": m["bizName"], "expr": m["fieldName"],
            "agg": m["agg"], "fieldName": m["fieldName"], "isCreateMetric": 1,
            "description": m["name"],
        } for m in measures]
    body = {"id": mid, "name": name, "bizName": bizname,
            "description": "e2e 夹具模型", "domainId": model.get("domainId", 1),
            "databaseId": DB_ID, "modelDetail": detail}
    r = call("POST", "/api/semantic/model/updateModel", body)
    print(f"model {name} id={mid} update -> {r.get('code')}")
    # 列同步（环境无关）：模型创建早于物理表结构变更（如共享库 e2e_join_probe 旧 schema 迁移加列）时，
    # 模型缺新列维度导致 join 条件在 Calcite 校验报 'Column not found'；按 require_dims 补建缺失维度
    for col in require_dims:
        det = (call("GET", f"/api/semantic/model/getModel/{mid}")["data"] or {}).get("modelDetail") or {}
        have = [d.get("bizName") for d in (det.get("dimensions") or [])]
        if col not in have:
            call("POST", f"/api/semantic/datasourceMetadata/{DB_ID}/model/{mid}/dimension",
                 {"name": col, "bizName": col, "expr": col, "semanticType": "CATEGORY"})
            print(f"model {name}: added missing dimension {col}")
    return mid


def ensure_dataset(name, bizname, model_ids):
    ds = None
    for dom in ("1", "5"):
        for d in call("GET", f"/api/semantic/dataSet/getDataSetList?domainId={dom}").get("data") or []:
            if d.get("name") == name:
                ds = d
    if not ds:
        call("POST", "/api/semantic/dataSet", {
            "name": name, "bizName": bizname, "description": "e2e 夹具数据集",
            "domainId": 1, "typeEnum": "DATASET",
            "dataSetDetail": {"dataSetModelConfigs": [
                {"id": mid, "includesAll": True} for mid in model_ids]}})
        for dom in ("1", "5"):
            for d in call("GET", f"/api/semantic/dataSet/getDataSetList?domainId={dom}").get("data") or []:
                if d.get("name") == name:
                    ds = d
    print("dataset", name, "id:", ds and ds.get("id"))
    return ds


# 标准 S2SQL 解析 prompt（与主链路助理一致，含 self-consistency 必需占位符）
DEFAULT_S2SQL_PROMPT = (
    "#Role: You are a data analyst experienced in SQL languages.\n"
    "#Task: You will be provided with a natural language question asked by users,please convert it to a SQL query so that relevant data could be returned by executing the SQL query against underlying database.\n"
    "#Rules:\n"
    "1.SQL columns and values must be mentioned in the `Schema`, DO NOT hallucinate.\n"
    "2.ALWAYS specify time range using `>`,`<`,`>=`,`<=` operator.\n"
    "3.DO NOT calculate date range using functions.\n"
    "4.DO NOT include time range in the where clause if not explicitly expressed in the `Question`.\n"
    "5.ALWAYS use `with` statement if nested aggregation is needed.\n"
    "6.ALWAYS enclose alias declared by `AS` command in underscores.\n"
    "7.Alias created by `AS` command must be in the same language ast the `Question`.\n"
    "#Exemplars: {{exemplar}}\n"
    "#Query: Question:{{question}},Schema:{{schema}},SideInfo:{{information}}")


def ensure_agent(name, description, dataset_ids, chat_model_id, viewers):
    # 环境无关：dataset_ids 支持 int 或 list（用例需要多个数据集可见时传 list，如 agent 6 的 join + 单值指标卡）
    if not isinstance(dataset_ids, (list, tuple)):
        dataset_ids = [dataset_ids]
    dataset_ids = [int(d) for d in dataset_ids]
    agents = call("GET", "/api/chat/agent/getAgentList")["data"] or []
    agent = find(agents, name=name)
    if not agent:
        donor = next((a for a in agents if a.get("id") == 1), None) or next(
            (a for a in agents if a.get("toolConfig")), None)
        s2 = ((donor or {}).get("chatAppConfig") or {}).get("S2SQL_PARSER") or {}
        call("POST", "/api/chat/agent", {
            "name": name, "description": description,
            "enableSearch": 0, "status": 1, "enableFeedback": 0,
            "chatAppConfig": {"S2SQL_PARSER": {
                "name": s2.get("name", "语义SQL解析"), "description": s2.get("description", ""),
                "enable": True, "chatModelId": chat_model_id, "thinkingLevel": None,
                "prompt": s2.get("prompt", "")}},
            "toolConfig": json.dumps({"tools": [
                {"id": "1", "type": "DATASET", "dataSetIds": dataset_ids}]}),
        })
        agents = call("GET", "/api/chat/agent/getAgentList")["data"] or []
        agent = find(agents, name=name)
    need = False
    cfg = agent.get("chatAppConfig") or {}
    s2 = cfg.get("S2SQL_PARSER") or {}
    if s2.get("chatModelId") != chat_model_id:
        s2["chatModelId"] = chat_model_id
        s2.setdefault("name", "语义SQL解析")
        s2["enable"] = True
        cfg["S2SQL_PARSER"] = s2
        need = True
    # prompt 模板必须包含 self-consistency 占位符（环境无关契约）：缺 {{exemplar}}/{{schema}} 时
    # 两路 prompt 恒为同一文本，被 prompt2Exemplar 去重成单路调用 → 永远单候选（session-tree ②③ 依赖多候选）。
    # 旧代夹具遗留的 "{{question}}" 最小 prompt 即该问题根因，这里统一对齐为标准模板。
    if "{{exemplar}}" not in (s2.get("prompt") or "") or "{{schema}}" not in (s2.get("prompt") or ""):
        s2["prompt"] = DEFAULT_S2SQL_PROMPT
        cfg["S2SQL_PARSER"] = s2
        need = True
    # REWRITE_MULTI_TURN 绑定夹具 mock 模型（环境无关）：mapper 的 LLM 二次判断
    # （EmbeddingMatchStrategy LLM filter）优先取 REWRITE_MULTI_TURN 的 chatModelConfig（仅在
    # enable=true 时由 AgentServiceImpl.convert 填充）；不绑定时落到默认 OpenAI demo 模型（不可达），
    # 60s 超时×重试把解析挂死，disableLLM 的失败 run 出不了 run:error 节点（session-tree ④）。
    # prompt 用 {{current_question}} 透传当前问题：多轮改写即恒等变换，不改变问题语义。
    rmt = cfg.get("REWRITE_MULTI_TURN") or {}
    if rmt.get("chatModelId") != chat_model_id or rmt.get("prompt") != "{{current_question}}":
        rmt.update({"name": "多轮对话改写", "enable": True,
                    "prompt": "{{current_question}}", "chatModelId": chat_model_id})
        cfg["REWRITE_MULTI_TURN"] = rmt
        need = True
    try:
        cur = json.loads(agent.get("toolConfig") or "{}")["tools"][0]["dataSetIds"]
    except Exception:
        cur = []
    if sorted(cur) != sorted(dataset_ids):
        agent["toolConfig"] = json.dumps({"tools": [
            {"id": "1", "type": "DATASET", "dataSetIds": dataset_ids}]})
        need = True
    if agent.get("enableFeedback") not in (0, "0", None):
        agent["enableFeedback"] = 0
        need = True
    for field, values in (("viewers", viewers), ("admins", ["admin"])):
        have = list(agent.get(field) or [])
        if not set(values).issubset(set(have)):
            agent[field] = have + [v for v in values if v not in have]
            need = True
    if need:
        agent["chatAppConfig"] = cfg
        r = call("PUT", "/api/chat/agent", agent)
        print(f"  agent {name} update -> {r.get('code')}")
    print("agent", name, "id:", agent.get("id"))
    return agent


# ================= winbuddy（agent 5 / chatbi Q1-Q2 主链路） =================
M_WB = ensure_model("winbuddy 用户消息", "winbuddy_user_message", "winbuddy_user_message",
                    {"user_id": "用户", "session_id": "会话", "msg_time": "消息时间"},
                    measures=[
                        {"name": "消息条数", "bizName": "message_count", "fieldName": "id", "agg": "COUNT"},
                        {"name": "会话数", "bizName": "session_count", "fieldName": "session_id", "agg": "COUNT_DISTINCT"},
                    ],
                    drop_dims=("id",),
                    dim_extras={"msg_time": {"dateType": "day"}})
DS_WB = ensure_dataset("winbuddy 数据集", "winbuddy_user_message_ds", [M_WB])
agent5 = ensure_agent("winbuddy 助理",
                      "chatbi Q1/Q2 主链路夹具（winbuddy 用户消息/会话数据）",
                      DS_WB["id"], CHAT_MODEL_ID, viewers=["e2e_bot"])

# ================= join 探测（agent 6 / agui-stream + chatbi Q3） =================
M_COMPANY = ensure_model("E2E join company", "e2e_join_company", "e2e_join_company",
                         {"company_name": "公司名称"})
M_PROBE = ensure_model("E2E join probe", "e2e_join_probe", "e2e_join_probe", {},
                       measures=[{"name": "探测金额", "bizName": "probe_amount",
                                  "fieldName": "probe_amount", "agg": "SUM"}],
                       require_dims=("company_id",))
M_ISOLATED = ensure_model("E2E join isolated", "e2e_join_isolated", "e2e_join_isolated",
                          {"note": "备注"})

metrics = call("GET", f"/api/semantic/metric/getMetricList/{M_PROBE}")["data"] or []
metric = find(metrics, bizName="probe_amount")
if metric and metric.get("name") != "探测金额":
    metric["name"] = "探测金额"
    metric["description"] = "e2e 夹具指标（SUM）"
    call("POST", "/api/semantic/metric/updateMetric", {
        k: metric.get(k) for k in ("id", "modelId", "domainId", "name", "bizName",
                                   "description", "metricDefineType",
                                   "metricDefineByMeasureParams", "sensitiveLevel")})
    print("metric rename -> done")

relas = call("GET", "/api/semantic/modelRela/list?domainId=1")["data"] or []
if not any((r.get("fromModelId"), r.get("toModelId")) == (M_PROBE, M_COMPANY) for r in relas):
    call("POST", "/api/semantic/modelRela", {
        "domainId": 1, "fromModelId": M_PROBE, "toModelId": M_COMPANY, "joinType": "left",
        "joinConditions": [{"leftField": "company_id", "rightField": "id", "operator": "="}]})
    print("modelRela probe->company created")
else:
    print("modelRela probe->company exists")

DS_JOIN = ensure_dataset("E2E join 探测数据集", "e2e_join_probe_ds",
                         [M_COMPANY, M_PROBE, M_ISOLATED])
# 单值指标卡用例（agui-stream「超音数总数是多少」）的 mock S2SQL 固定引用种子 demo 数据集「超音数数据集」；
# 该数据集由应用种子脚本（data-*-demo.sql）在所有部署形态创建，按名称查找、存在才加入，环境无关。
# 不加入则 agent 6 语义解析不到该数据集，解析挂起、无「数据查询」节点（accept-pr79 报告 §三.1）。
agent6_datasets = [DS_JOIN["id"], DS_WB["id"]]
# 种子 demo 数据集挂在种子域下（域 id 随环境不同），逐域按名称查找（应用种子常量名，环境无关）
demo_ds = None
for dom in call("GET", "/api/semantic/domain/getDomainList")["data"] or []:
    for d in call("GET", f"/api/semantic/dataSet/getDataSetList?domainId={dom['id']}")["data"] or []:
        if d.get("name") == "超音数数据集":
            demo_ds = d
            break
    if demo_ds:
        break
if demo_ds and demo_ds.get("id") not in agent6_datasets:
    agent6_datasets.append(demo_ds["id"])
    print(f"agent6 += demo dataset 超音数数据集 id={demo_ds['id']}")
else:
    print("agent6: demo dataset 超音数数据集 not found (seed demo data absent); single-value case stays on winbuddy dataset")
agent6 = ensure_agent("E2E join 探测助手",
                      "e2e 夹具：AG-UI 流 + join 图守卫用例（agui-stream.spec/chatbi Q3）",
                      agent6_datasets, CHAT_MODEL_ID, viewers=["e2e_bot"])

# ---- 多候选夹具 exemplar（session-tree ②③ 需要 >=2 候选，环境无关契约）----
# self-consistency 的两路 prompt 从 exemplar 召回构造：召回为空时两路 prompt 完全相同，
# 会被 prompt2Exemplar 的 Map 按 Prompt 去重成单路调用 → 永远单候选。给 agent 6 预置两条
# 启用 memory（问题贴近探针问法），保证召回 >=2 条、两路 exemplar 顺序不同 → 两次独立
# LLM 调用（mock 对「对比」问法交替返回两条不同 S2SQL）→ 2 个候选分支。
# 注意：两条样例问题必须与探针问法有措辞差异（相似度 <=0.989，否则 PromptHelper 把它们放进
# 必选 same 桶、两路 prompt 完全一致被 Map 去重成单路调用，永远单候选）
# 问题措辞刻意与探针问法拉开距离（embedding 相似度需低于 PromptHelper 的 0.989 阈值，
# 否则两条样例都进必选 same 桶、两路 prompt 一致被去重成单路调用）；样例 SQL 内容无关紧要，
# 实际返回的 S2SQL 由 mock 按问题关键词决定，这里只为让两路 prompt 文本不同。
TREE_MEM_QA = [
    ("上个月新增了多少条探测相关的记录？",
     "SELECT 公司名称, SUM(探测金额) FROM `E2E join 探测数据集` GROUP BY 公司名称 LIMIT 200 OFFSET 0"),
    ("帮我看看探测数据的整体数据质量情况",
     "SELECT 公司名称, SUM(探测金额) FROM `E2E join 探测数据集` GROUP BY 公司名称 LIMIT 100 OFFSET 0"),
]
mem_page = call("POST", "/api/chat/memory/pageMemories",
                {"agentId": agent6.get("id"), "current": 1, "pageSize": 100})
mem_list = (mem_page.get("data") or {}).get("list") or []
# 旧代多候选样例清理：多候选夹具独占 agent 6 的 memory collection，
# 不属于本轮 TREE_MEM_QA 的启用 memory 一律停用（旧 exemplar 相似度过高会破坏两路 prompt 差异化）
new_questions = {q for q, _ in TREE_MEM_QA}
for mem in mem_list:
    if (mem.get("question") or "") not in new_questions:
        call("POST", "/api/chat/memory/updateMemory",
             {"id": mem["id"], "agentId": agent6.get("id"),
              "question": mem.get("question"), "s2sql": mem.get("s2sql"), "status": "DISABLED"})
        print(f"legacy memory disabled id={mem['id']}")
for q, sql in TREE_MEM_QA:
    mem = find(mem_list, question=q)
    if not mem:
        call("POST", "/api/chat/memory/createMemory", {
            "agentId": agent6.get("id"), "question": q, "s2sql": sql, "status": "ENABLED"})
        mem_page = call("POST", "/api/chat/memory/pageMemories",
                        {"agentId": agent6.get("id"), "current": 1, "pageSize": 100})
        mem_list = (mem_page.get("data") or {}).get("list") or []
        mem = find(mem_list, question=q)
    if mem:
        # updateMemory(ENABLED) 才会把 exemplar 写入向量库（幂等：重复 enable 重复写入同一条，无副作用）；
        # 仅 create 不落向量库，且跨环境重建向量库后需要这里补写
        call("POST", "/api/chat/memory/updateMemory",
             {"id": mem["id"], "agentId": agent6.get("id"),
              "question": q, "s2sql": sql, "status": "ENABLED"})
        print(f"memory ensured id={mem['id']}")
print("tree multi-candidate exemplars ensured:", len(TREE_MEM_QA))

# ---- http-main-chain.mjs 需要能看到 agent 1 的 toolConfig ----
agents = call("GET", "/api/chat/agent/getAgentList")["data"] or []
agent1 = find(agents, id=1)
if agent1:
    viewers = list(agent1.get("viewers") or [])
    if "e2e_bot" not in viewers:
        agent1["viewers"] = viewers + ["e2e_bot"]
        call("PUT", "/api/chat/agent", agent1)
        print("agent1 viewers += e2e_bot")

# ---- 步骤 4：夹具模型可见性授权（host 侧 JDBC，模式匹配环境无关） ----
subprocess.run(
    ["java", "-cp", os.pathsep.join([os.path.join(here, 'grant_model_vis.java'), pg_jar]),
     os.path.join(here, "grant_model_vis.java")],
    check=True, env=env,
)
# ---- 步骤 5：共享夹具库实例侧配置对齐（demo 数据源 JDBC + embedding store，DATASOURCE_JDBC_URL 参数驱动）----
# 修复 accept-pr79 报告 §三.1：同一夹具库在容器/原生部署间切换无需手工 UPDATE（align_instance_db_config.java）
align_env = dict(env)
align_env["DATASOURCE_JDBC_URL"] = CFG["DATASOURCE_JDBC_URL"]
subprocess.run(
    ["java", "-cp", os.pathsep.join([os.path.join(here, 'align_instance_db_config.java'), pg_jar]),
     os.path.join(here, "align_instance_db_config.java")],
    check=True, env=align_env,
)

print("DONE fixtures:",
      json.dumps({"datasourceId": DB_ID, "winbuddyModel": M_WB, "winbuddyDataset": DS_WB["id"],
                  "agent5Id": agent5.get("id"), "joinDataset": DS_JOIN["id"],
                  "agent6Id": agent6.get("id"), "chatModelId": CHAT_MODEL_ID,
                  "profile": os.path.basename(CFG["_env_file"])}, ensure_ascii=False))
