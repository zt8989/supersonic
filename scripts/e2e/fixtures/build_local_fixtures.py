#!/usr/bin/env python3
"""本机 e2e 夹具构建（改造自 build_join_fixtures.py，适配本机部署）。

与原版的差异（本机无 docker/mysql，统一走本地 PostgreSQL）：
- 数据源：复用/创建指向 127.0.0.1:5432/postgres 的 POSTGRESQL 数据源（表已由 make_local_tables.java 灌好）
- winbuddy 助理（agent 5）：winbuddy 用户消息模型 + winbuddy 数据集，S2SQL 绑 magpie 模型（id=2）
- join 探测夹具（agent 6）：company/probe/isolated 三模型 + join 数据集，S2SQL 绑 e2e-s2sql-mock
  （Round C 复盘缺口 #2：agent 6 是 agui-stream 与 thinking-status-transition 浏览器用例的
  解析入口（E2E_AG_UI_AGENT_ID 默认 6），原绑 magpie 真实网关时首块静默间隙导致 transition
  浏览器用例 flaky（retry 才绿）；改绑 golden 回放 mock 后解析确定性、零真实网关依赖；
  golden/llm-golden.json 已含其标准问法「各公司名称的探测金额是多少」）
- e2e-s2sql-mock 模型：创建/复用（baseUrl 由 E2E_S2SQL_MOCK_BASE_URL 注入，
  缺省 127.0.0.1:18001/v1 本机原生口径）

用法：python3 fixtures/build_local_fixtures.py [--base http://localhost:9080]
前置：实例已启动；make_local_tables.java 已执行（表与数据就位）；fixtures/s2sql_mock.py 已启动。
"""
import argparse, json, os, urllib.request, urllib.error

parser = argparse.ArgumentParser()
parser.add_argument("--base", default=os.environ.get("E2E_BASE_URL", "http://localhost:9080"))
args = parser.parse_args()
BASE = args.base.rstrip("/")

USER = os.environ.get("E2E_ADMIN_USER", "admin")
PASSWORD = os.environ.get("E2E_ADMIN_PASSWORD", "123456")
PASSWORD_CIPHER = "e6+jQ26AESREiBBuKM1u1A=="
if PASSWORD != "123456":
    raise SystemExit("本脚本仅支持 E2E_ADMIN_PASSWORD=123456（密文常量口径，见 account.ts）")

MAGPIE_MODEL_ID = 2  # s2_chat_model id=2 "magpie"，baseUrl 127.0.0.1:3425/v1
# S2SQL 解析 mock（golden 回放版，仓库内 fixtures/s2sql_mock.py）；
# 环境无关：baseUrl 必须可按环境注入，缺省仅本机原生部署口径
S2SQL_MOCK_BASE_URL = os.environ.get("E2E_S2SQL_MOCK_BASE_URL", "http://127.0.0.1:18001/v1")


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


# ---- 数据源：本机 PostgreSQL ----
dbs = call("GET", "/api/semantic/database/getDatabaseList")
db = find([d for d in (dbs.get("data") or [])
           if d.get("type") == "POSTGRESQL" and "127.0.0.1:5432" in (d.get("url") or "")])
if not db:
    r = call("POST", "/api/semantic/database/createOrUpdateDatabase", {
        "name": "local-pg", "description": "本机 e2e 夹具数据库（winbuddy + join 探测表）",
        "type": "POSTGRESQL",
        "url": "jdbc:postgresql://127.0.0.1:5432/postgres",
        "username": "postgres", "password": "postgres",
        "admins": ["admin"], "viewers": ["admin"],
    })
    db = r.get("data") or {}
    if not db.get("id"):
        db = find([d for d in (call("GET", "/api/semantic/database/getDatabaseList").get("data") or [])
                   if d.get("type") == "POSTGRESQL"], name="local-pg") or {}
DB_ID = db.get("id")
print("datasource local-pg id:", DB_ID)
assert DB_ID, "未能定位/创建本机 PG 数据源"


def list_all_models():
    out = []
    for dom in ("1", "2", "3", "4", "5"):
        out.extend(call("GET", f"/api/semantic/model/getModelList/{dom}").get("data") or [])
    return out


def ensure_model(name, bizname, table, dim_renames, measures=None, drop_dims=(), dim_extras=None):
    model = find(list_all_models(), name=name)
    if not model:
        r = call("POST", f"/api/semantic/datasourceMetadata/{DB_ID}/model", {
            "name": name, "bizName": bizname, "description": "本机 e2e 夹具模型",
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
            "description": "本机 e2e 夹具模型", "domainId": model.get("domainId", 1),
            "databaseId": DB_ID, "modelDetail": detail}
    r = call("POST", "/api/semantic/model/updateModel", body)
    print(f"model {name} id={mid} update -> {r.get('code')}")
    return mid


def ensure_dataset(name, bizname, model_ids):
    ds = None
    for dom in ("1", "5"):
        for d in call("GET", f"/api/semantic/dataSet/getDataSetList?domainId={dom}").get("data") or []:
            if d.get("name") == name:
                ds = d
    if not ds:
        call("POST", "/api/semantic/dataSet", {
            "name": name, "bizName": bizname, "description": "本机 e2e 夹具数据集",
            "domainId": 1, "typeEnum": "DATASET",
            "dataSetDetail": {"dataSetModelConfigs": [
                {"id": mid, "includesAll": True} for mid in model_ids]}})
        for dom in ("1", "5"):
            for d in call("GET", f"/api/semantic/dataSet/getDataSetList?domainId={dom}").get("data") or []:
                if d.get("name") == name:
                    ds = d
    print("dataset", name, "id:", ds and ds.get("id"))
    return ds


def ensure_agent(agent_id, name, description, dataset_id, chat_model_id, viewers):
    agents = call("GET", "/api/chat/agent/getAgentList")["data"] or []
    agent = find(agents, name=name)
    need_create = not agent
    if need_create:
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
                {"id": "1", "type": "DATASET", "dataSetIds": [int(dataset_id)]}]}),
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
    try:
        cur = json.loads(agent.get("toolConfig") or "{}")["tools"][0]["dataSetIds"]
    except Exception:
        cur = []
    if cur != [int(dataset_id)]:
        agent["toolConfig"] = json.dumps({"tools": [
            {"id": "1", "type": "DATASET", "dataSetIds": [int(dataset_id)]}]})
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
agent5 = ensure_agent(5, "winbuddy 助理",
                      "chatbi Q1/Q2 主链路夹具（winbuddy 用户消息/会话数据，S2SQL 绑 magpie）",
                      DS_WB["id"], MAGPIE_MODEL_ID, viewers=["e2e_bot"])

# ================= join 探测（agent 6 / agui-stream + chatbi Q3） =================
M_COMPANY = ensure_model("E2E join company", "e2e_join_company", "e2e_join_company",
                         {"company_name": "公司名称"})
M_PROBE = ensure_model("E2E join probe", "e2e_join_probe", "e2e_join_probe", {},
                       measures=[{"name": "探测金额", "bizName": "probe_amount",
                                  "fieldName": "probe_amount", "agg": "SUM"}])
M_ISOLATED = ensure_model("E2E join isolated", "e2e_join_isolated", "e2e_join_isolated",
                          {"note": "备注"})

metrics = call("GET", f"/api/semantic/metric/getMetricList/{M_PROBE}")["data"] or []
metric = find(metrics, bizName="probe_amount")
if metric and metric.get("name") != "探测金额":
    metric["name"] = "探测金额"
    metric["description"] = "本机 e2e 夹具指标（SUM）"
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
# ---- e2e-s2sql-mock 模型（agent 6 解析用；缺口 #2：脱离 magpie 真实网关） ----
mock_models = call("GET", "/api/chat/model/getModelList")["data"] or []
mock_model = find(mock_models, name="e2e-s2sql-mock")
if not mock_model:
    call("POST", "/api/chat/model", {
        "name": "e2e-s2sql-mock",
        "config": {"provider": "OPEN_AI",
                   "baseUrl": S2SQL_MOCK_BASE_URL,
                   "apiKey": "sk-e2e", "modelName": "e2e-s2sql-mock",
                   "temperature": 0, "timeOut": 60}})
    mock_model = find(call("GET", "/api/chat/model/getModelList")["data"], name="e2e-s2sql-mock")
MOCK_MODEL_ID = mock_model and mock_model.get("id")
assert MOCK_MODEL_ID, "e2e-s2sql-mock 模型创建失败"
print("mock chat model e2e-s2sql-mock id:", MOCK_MODEL_ID, "baseUrl:", S2SQL_MOCK_BASE_URL)

agent6 = ensure_agent(6, "E2E join 探测助手",
                      "e2e 夹具：AG-UI 流 + join 图守卫用例（agui-stream.spec/chatbi Q3）",
                      DS_JOIN["id"], MOCK_MODEL_ID, viewers=["e2e_bot"])

# ---- 艺人夹具模型 + 数据集（thinking-levels 透传问答前提，Round C 复盘缺口 #1） ----
# 与 build_join_fixtures.py 同口径：维度「艺人」+ 指标「粉丝数」，透传问法
# 「艺人的粉丝数是多少」只有命中该语义才会发起解析 LLM 调用。
M_ARTIST = ensure_model("E2E 艺人信息", "e2e_artist", "e2e_artist", {"artist_name": "艺人"},
                        measures=[{"name": "粉丝数", "bizName": "fan_count",
                                   "fieldName": "fan_count", "agg": "SUM"}])
DS_ARTIST = ensure_dataset("E2E 艺人信息数据集", "e2e_artist_ds", [M_ARTIST])
assert DS_ARTIST and DS_ARTIST.get("id"), "艺人夹具数据集创建失败"

# ---- http-main-chain.mjs 需要能看到 agent 1 的 toolConfig ----
agents = call("GET", "/api/chat/agent/getAgentList")["data"] or []
agent1 = find(agents, id=1)
if agent1:
    viewers = list(agent1.get("viewers") or [])
    if "e2e_bot" not in viewers:
        agent1["viewers"] = viewers + ["e2e_bot"]
        call("PUT", "/api/chat/agent", agent1)
        print("agent1 viewers += e2e_bot")

print("DONE local fixtures:",
      json.dumps({"datasourceId": DB_ID, "winbuddyModel": M_WB, "winbuddyDataset": DS_WB["id"],
                  "agent5Id": agent5.get("id"), "joinDataset": DS_JOIN["id"],
                  "agent6Id": agent6.get("id"), "artistDataset": DS_ARTIST["id"]}, ensure_ascii=False))
