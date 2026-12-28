#!/usr/bin/env python3
"""幂等重建 join 探测夹具（agent 6 + join 数据集 + mock 模型，#71 e2e 环境恢复）。

用法：python3 fixtures/build_join_fixtures.py [--base http://localhost:9080]
前置：目标实例已启动，能用 E2E_ADMIN_USER/E2E_ADMIN_PASSWORD（默认 admin/123456）登录。
数据源：数据源「e2e-join-mysql」须已存在（容器 supersonic-e2e-mysql，见 e2e-spec.md §7.2）；
       若不存在且本机 docker 可用，先执行 setup-env.sh mysql 建容器与库表。
"""
import argparse, json, os, urllib.request, urllib.error

parser = argparse.ArgumentParser()
parser.add_argument("--base", default=os.environ.get("E2E_BASE_URL", "http://localhost:9080"))
args = parser.parse_args()
BASE = args.base.rstrip("/")

USER = os.environ.get("E2E_ADMIN_USER", "admin")
PASSWORD = os.environ.get("E2E_ADMIN_PASSWORD", "123456")
# 前端登录密文口径为 CryptoJS AES-ECB（key=supersonic@2024，15 字节 key 走非标准 9 轮，
# 常规库无法复现）；密码固定 '123456' 时密文为已知常量（见 e2e/support/account.ts）。
PASSWORD_CIPHER = "e6+jQ26AESREiBBuKM1u1A=="
if PASSWORD != "123456":
    raise SystemExit("本脚本仅支持 E2E_ADMIN_PASSWORD=123456（密文常量口径，见 account.ts）")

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

# ---- 数据源 e2e-join-mysql ----
dbs = call("GET", "/api/semantic/database/getDatabaseList")
db = find(dbs.get("data") if isinstance(dbs.get("data"), list) else [], name="e2e-join-mysql")
if not db:
    r = call("POST", "/api/semantic/database/createOrUpdateDatabase", {
        "name": "e2e-join-mysql", "description": "e2e join 探测夹具数据库（容器 supersonic-e2e-mysql）",
        "type": "MYSQL",
        "url": "jdbc:mysql://supersonic-e2e-mysql:3306/e2e_join?useUnicode=true&characterEncoding=utf8&useSSL=false",
        "username": "e2e", "password": "e2e_pass", "admins": ["admin"], "viewers": ["admin"],
    })
    db = r.get("data") or {}
DB_ID = db.get("id")
print("datasource e2e-join-mysql id:", DB_ID)

# ---- 模型（含维度中文名 / 探测金额度量） ----
def list_all_models():
    out = []
    for dom in ("1", "2", "3", "4", "5"):
        r = call("GET", f"/api/semantic/model/getModelList/{dom}")
        out.extend(r.get("data") or [])
    return out

def ensure_model(name, bizname, table, dim_renames, measure=None):
    model = find(list_all_models(), name=name)
    if not model:
        r = call("POST", f"/api/semantic/datasourceMetadata/{DB_ID}/model", {
            "name": name, "bizName": bizname, "description": "e2e join 探测夹具模型",
            "domainId": 1, "table": table})
        model = r.get("data") or {}
        if not model.get("id"):
            model = find(list_all_models(), name=name) or {}
    mid = model["id"]
    detail = (call("GET", f"/api/semantic/model/getModel/{mid}")["data"] or {}).get("modelDetail") or {}
    for dim in detail.get("dimensions") or []:
        if dim.get("bizName") in dim_renames:
            dim["name"] = dim_renames[dim["bizName"]]
            dim["description"] = dim_renames[dim["bizName"]]
    if measure:
        detail["measures"] = [{
            "name": measure["name"], "bizName": measure["expr"], "expr": measure["expr"],
            "agg": "SUM", "fieldName": measure["expr"], "isCreateMetric": 1,
            "description": measure["name"],
        }]
    body = {"id": mid, "name": name, "bizName": bizname,
            "description": "e2e join 探测夹具模型", "domainId": model.get("domainId", 1),
            "databaseId": DB_ID, "modelDetail": detail}
    r = call("POST", "/api/semantic/model/updateModel", body)
    print(f"model {name} id={mid} update -> {r.get('code')}")
    return mid

M_COMPANY = ensure_model("E2E join company", "e2e_join_company", "e2e_join_company",
                         {"company_name": "公司名称"})
M_PROBE = ensure_model("E2E join probe", "e2e_join_probe", "e2e_join_probe", {},
                       measure={"name": "探测金额", "expr": "probe_amount"})
M_ISOLATED = ensure_model("E2E join isolated", "e2e_join_isolated", "e2e_join_isolated",
                          {"note": "备注"})

# ---- 指标 探测金额（updateModel 的 measure 已 isCreateMetric 落库；这里只改显示名） ----
metrics = call("GET", f"/api/semantic/metric/getMetricList/{M_PROBE}")["data"] or []
metric = find(metrics, bizName="probe_amount")
if metric and metric.get("name") != "探测金额":
    metric["name"] = "探测金额"
    metric["description"] = "e2e join 探测夹具指标（SUM）"
    r = call("POST", "/api/semantic/metric/updateMetric", {
        k: metric.get(k) for k in ("id", "modelId", "domainId", "name", "bizName",
                                   "description", "metricDefineType",
                                   "metricDefineByMeasureParams", "sensitiveLevel")})
    print("metric rename ->", r.get("code"))

# ---- join 关系 probe.company_id -> company.id ----
relas = call("GET", "/api/semantic/modelRela/list?domainId=1")["data"] or []
if not any((r.get("fromModelId"), r.get("toModelId")) == (M_PROBE, M_COMPANY) for r in relas):
    call("POST", "/api/semantic/modelRela", {
        "domainId": 1, "fromModelId": M_PROBE, "toModelId": M_COMPANY, "joinType": "left",
        "joinConditions": [{"leftField": "company_id", "rightField": "id", "operator": "="}]})
    print("modelRela probe->company created")
else:
    print("modelRela probe->company exists")

# ---- 数据集 E2E join 探测数据集 ----
ds = None
for dom in ("1", "5"):
    for d in call("GET", f"/api/semantic/dataSet/getDataSetList?domainId={dom}")["data"] or []:
        if d.get("name") == "E2E join 探测数据集":
            ds = d
if not ds:
    call("POST", "/api/semantic/dataSet", {
        "name": "E2E join 探测数据集", "bizName": "e2e_join_probe_ds",
        "description": "e2e 夹具：2 个有 join 关系的模型 + 1 个孤立模型（Q3 图守卫回归 + agui 用例）",
        "domainId": 1, "typeEnum": "DATASET",
        "dataSetDetail": {"dataSetModelConfigs": [
            {"id": M_COMPANY, "includesAll": True},
            {"id": M_PROBE, "includesAll": True},
            {"id": M_ISOLATED, "includesAll": True},
        ]}})
    for dom in ("1", "5"):
        for d in call("GET", f"/api/semantic/dataSet/getDataSetList?domainId={dom}")["data"] or []:
            if d.get("name") == "E2E join 探测数据集":
                ds = d
DS_ID = ds["id"]
print("join dataset id:", DS_ID)

# ---- 艺人夹具模型 + 数据集（thinking-levels 透传问答前提，Round C 复盘缺口 #1） ----
# 透传问法「艺人的粉丝数是多少」只有命中含艺人语义（维度「艺人」+指标「粉丝数」）的数据集，
# schema 映射才会产生候选、解析链路才会发起 LLM 调用（被 openai_mock 拦截）；绑定缺艺人语义
# 的数据集时映射零命中 → 不发 LLM 请求 → mock 侧 300s 空轮询（Round C 实测根因）。
M_ARTIST = ensure_model("E2E 艺人信息", "e2e_artist", "e2e_artist", {"artist_name": "艺人"},
                        measure={"name": "粉丝数", "expr": "fan_count"})

ds_artist = None
for dom in ("1", "5"):
    for d in call("GET", f"/api/semantic/dataSet/getDataSetList?domainId={dom}")["data"] or []:
        if d.get("name") == "E2E 艺人信息数据集":
            ds_artist = d
if not ds_artist:
    call("POST", "/api/semantic/dataSet", {
        "name": "E2E 艺人信息数据集", "bizName": "e2e_artist_ds",
        "description": "e2e 夹具：艺人语义数据集（thinking-levels 透传问答的前提绑定）",
        "domainId": 1, "typeEnum": "DATASET",
        "dataSetDetail": {"dataSetModelConfigs": [{"id": M_ARTIST, "includesAll": True}]}})
    for dom in ("1", "5"):
        for d in call("GET", f"/api/semantic/dataSet/getDataSetList?domainId={dom}")["data"] or []:
            if d.get("name") == "E2E 艺人信息数据集":
                ds_artist = d
assert ds_artist and ds_artist.get("id"), "艺人夹具数据集创建失败"
ARTIST_DS_ID = ds_artist["id"]
print("artist dataset id:", ARTIST_DS_ID)

# ---- chat model e2e-s2sql-mock ----
models = call("GET", "/api/chat/model/getModelList")["data"] or []
mock_model = find(models, name="e2e-s2sql-mock")
if not mock_model:
    call("POST", "/api/chat/model", {
        "name": "e2e-s2sql-mock",
        "config": {"provider": "OPEN_AI",
                   "baseUrl": os.environ.get("E2E_S2SQL_MOCK_BASE_URL",
                                             "http://host.docker.internal:18001/v1"),
                   "apiKey": "sk-e2e", "modelName": "e2e-s2sql-mock",
                   "temperature": 0, "timeOut": 60}})
    mock_model = find(call("GET", "/api/chat/model/getModelList")["data"], name="e2e-s2sql-mock")
MOCK_MODEL_ID = mock_model["id"]
print("mock chat model id:", MOCK_MODEL_ID)

# ---- 助理 6 E2E join 探测助手 ----
agents = call("GET", "/api/chat/agent/getAgentList")["data"] or []
agent6 = find(agents, name="E2E join 探测助手")
if not agent6:
    donor = next((a for a in agents if a.get("id") == 5), None) or next(
        (a for a in agents if a.get("toolConfig")), None)
    s2 = ((donor or {}).get("chatAppConfig") or {}).get("S2SQL_PARSER") or {}
    agent6_body = {
        "name": "E2E join 探测助手",
        "description": "e2e 夹具：AG-UI 流 + join 图守卫用例（agui-stream.spec/chatbi Q3）",
        "enableSearch": 0, "status": 1, "enableFeedback": 0,
        "chatAppConfig": {"S2SQL_PARSER": {
            "name": s2.get("name", "语义SQL解析"), "description": s2.get("description", ""),
            "enable": True, "chatModelId": MOCK_MODEL_ID, "thinkingLevel": None,
            "prompt": s2.get("prompt", "")}},
        "toolConfig": json.dumps({"tools": [
            {"id": "1", "type": "DATASET", "dataSetIds": [int(DS_ID)]}]}),
    }
    call("POST", "/api/chat/agent", agent6_body)
    agents = call("GET", "/api/chat/agent/getAgentList")["data"] or []
    agent6 = find(agents, name="E2E join 探测助手")
need = False
cfg = agent6.get("chatAppConfig") or {}
s2 = cfg.get("S2SQL_PARSER") or {}
if s2.get("chatModelId") != MOCK_MODEL_ID:
    s2["chatModelId"] = MOCK_MODEL_ID
    s2.setdefault("name", "语义SQL解析"); s2["enable"] = True
    cfg["S2SQL_PARSER"] = s2
    need = True
try:
    cur = json.loads(agent6.get("toolConfig") or "{}")["tools"][0]["dataSetIds"]
except Exception:
    cur = []
if cur != [int(DS_ID)]:
    agent6["toolConfig"] = json.dumps({"tools": [{"id": "1", "type": "DATASET",
                                                  "dataSetIds": [int(DS_ID)]}]})
    need = True
if agent6.get("enableFeedback") not in (0, "0"):
    agent6["enableFeedback"] = 0
    need = True
if need:
    agent6["chatAppConfig"] = cfg
    call("PUT", "/api/chat/agent", agent6)
print("agent6 id:", agent6["id"])

# ---- winbuddy 助理（agent 5）：join 字段题目不走它；确保 enableFeedback=0 ----
agents = call("GET", "/api/chat/agent/getAgentList")["data"] or []
agent5 = find(agents, id=5)
if agent5 and agent5.get("enableFeedback") not in (0, "0", None):
    agent5["enableFeedback"] = 0
    call("PUT", "/api/chat/agent", agent5)
    print("agent5 enableFeedback -> 0")

# ---- http-main-chain.mjs 需要能看到 donor 助理（agent 1）的 toolConfig ----
agent1 = find(agents, id=1)
if agent1:
    viewers = list(agent1.get("viewers") or [])
    if "e2e_bot" not in viewers:
        agent1["viewers"] = viewers + ["e2e_bot"]
        call("PUT", "/api/chat/agent", agent1)
        print("agent1 viewers += e2e_bot")

print("DONE join fixtures:",
      json.dumps({"datasourceId": DB_ID, "datasetId": DS_ID,
                  "artistDatasetId": ARTIST_DS_ID,
                  "mockModelId": MOCK_MODEL_ID, "agent6Id": agent6["id"]}, ensure_ascii=False))
