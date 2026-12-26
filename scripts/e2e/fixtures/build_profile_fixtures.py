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
pg_jar = os.environ.get(
    "PG_JDBC_JAR",
    os.path.expandvars(r"%USERPROFILE%\Documents\workspace\supersonic_deploy"
                       r"\release\supersonic-standalone-1.0.0-SNAPSHOT\lib\postgresql-42.7.5.jar"),
)
subprocess.run(
    ["java", "-cp", f"{os.path.join(here, 'make_fixture_tables.java')};{pg_jar}",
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


def ensure_model(name, bizname, table, dim_renames, measures=None, drop_dims=(), dim_extras=None):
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


def ensure_agent(name, description, dataset_id, chat_model_id, viewers):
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
agent5 = ensure_agent("winbuddy 助理",
                      "chatbi Q1/Q2 主链路夹具（winbuddy 用户消息/会话数据）",
                      DS_WB["id"], CHAT_MODEL_ID, viewers=["e2e_bot"])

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
agent6 = ensure_agent("E2E join 探测助手",
                      "e2e 夹具：AG-UI 流 + join 图守卫用例（agui-stream.spec/chatbi Q3）",
                      DS_JOIN["id"], CHAT_MODEL_ID, viewers=["e2e_bot"])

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
    ["java", "-cp", f"{os.path.join(here, 'grant_model_vis.java')};{pg_jar}",
     os.path.join(here, "grant_model_vis.java")],
    check=True, env=env,
)

print("DONE fixtures:",
      json.dumps({"datasourceId": DB_ID, "winbuddyModel": M_WB, "winbuddyDataset": DS_WB["id"],
                  "agent5Id": agent5.get("id"), "joinDataset": DS_JOIN["id"],
                  "agent6Id": agent6.get("id"), "chatModelId": CHAT_MODEL_ID,
                  "profile": os.path.basename(CFG["_env_file"])}, ensure_ascii=False))
