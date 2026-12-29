#!/usr/bin/env python3
"""幂等注册「进件」业务数据源（容器 Oracle 真库）+ join 模型 + 进件数据集。

用法：python3 fixtures/build_oracle_intake_fixture.py [--base http://localhost:9080]
前置：
  1. docker/oracle-free 容器栈已启动且初始化完成（MWEIS schema 就绪）；
  2. 目标 supersonic 实例可登录（E2E_ADMIN_USER，默认 admin；E2E_ADMIN_PASSWORD 仅支持
     既有 e2e 夹具约定的 123456，其余值会显式报错，见 e2e/support/account.ts）。
所有环境差异走环境变量：
  ORACLE_JDBC_HOST      实例侧可达的 Oracle 主机（默认 host.docker.internal，适用于容器内实例；
                        本机原生 supersonic 实例应设 localhost，详见 docker/oracle-free/README.md §4）
  ORACLE_JDBC_PORT      宿主机端口（默认 15216）
  ORACLE_JDBC_SERVICE   服务名（默认 FREEPDB1）
  ORACLE_MWEIS_USER     进件 schema 用户（默认 MWEIS）
  ORACLE_MWEIS_PASSWORD 进件 schema 密码（必填，无默认值；值见未入库的 docker/oracle-free/.env
                        中的 MWEIS_SCHEMA_PASSWORD）
产出：数据源「进件Oracle」、模型「进件授信申请/进件放款申请」（HX_ORG_CUS_ID 左连接）、
     数据集「进件数据集」。全程幂等，可重复执行（已存在的对象按本脚本配置回写）。
"""
import argparse
import json
import os
import urllib.error
import urllib.request

parser = argparse.ArgumentParser()
parser.add_argument("--base", default=os.environ.get("E2E_BASE_URL", "http://localhost:9080"))
args = parser.parse_args()
BASE = args.base.rstrip("/")

USER = os.environ.get("E2E_ADMIN_USER", "admin")
PASSWORD = os.environ.get("E2E_ADMIN_PASSWORD", "123456")
# 前端登录密文口径为 CryptoJS AES-ECB（key 为 15 字节常量，见 e2e/support/account.ts）；
# 密码固定 '123456' 时密文为已知常量（与 build_join_fixtures.py 同口径）。
PASSWORD_CIPHER = "e6+jQ26AESREiBBuKM1u1A=="
if PASSWORD != "123456":
    raise SystemExit("本脚本仅支持 E2E_ADMIN_PASSWORD=123456（密文常量口径，见 account.ts）")

DB_NAME = os.environ.get("ORACLE_DATASOURCE_NAME", "进件Oracle")
JDBC_HOST = os.environ.get("ORACLE_JDBC_HOST", "host.docker.internal")
JDBC_PORT = os.environ.get("ORACLE_JDBC_PORT", "15216")
JDBC_SERVICE = os.environ.get("ORACLE_JDBC_SERVICE", "FREEPDB1")
ORA_USER = os.environ.get("ORACLE_MWEIS_USER", "MWEIS")
ORA_PASSWORD = os.environ.get("ORACLE_MWEIS_PASSWORD")
if not ORA_PASSWORD:
    raise SystemExit("缺少环境变量 ORACLE_MWEIS_PASSWORD：请设为 docker/oracle-free/.env 中 "
                     "MWEIS_SCHEMA_PASSWORD 的值（见 docker/oracle-free/README.md §4）")
JDBC_URL = f"jdbc:oracle:thin:@//{JDBC_HOST}:{JDBC_PORT}/{JDBC_SERVICE}"

MODEL_CREDIT = "MWEIS_CREDIT_APPLY"
MODEL_LOAN = "MWEIS_LOAN_APPLY"
DATASET_NAME = "进件数据集"


def parse_json(raw, context):
    text = raw.decode("utf-8", errors="replace") if isinstance(raw, (bytes, bytearray)) else str(raw)
    try:
        return json.loads(text)
    except ValueError:
        raise SystemExit(f"{context} 返回非 JSON 响应：{text[:300]}")


def http(method, path, body=None, token=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(BASE + path, method=method, headers=headers,
                                 data=json.dumps(body).encode() if body is not None else None)
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            raw = resp.read()
    except urllib.error.HTTPError as e:
        raw = e.read()
        e.close()
        return parse_json(raw, f"HTTP {e.code} {method} {path}")
    except urllib.error.URLError as e:
        raise SystemExit(f"无法连接目标实例 {BASE}：{e.reason}（实例未启动？先启动 supersonic 实例后重试；"
                         f"容器 Oracle 本身见 docker/oracle-free/README.md）")
    return parse_json(raw, f"{method} {path}")


login = http("POST", "/api/auth/user/login", {"name": USER, "password": PASSWORD_CIPHER})
if login.get("code") != 200:
    raise SystemExit(f"登录失败: {login}")
TOKEN = login.get("data")
if not TOKEN:
    raise SystemExit(f"登录响应缺少 data token: {login}")


def call(method, path, body=None):
    r = http(method, path, body, TOKEN)
    if r.get("code") not in (200, None):
        print(f"  !! {method} {path} -> code={r.get('code')} msg={str(r.get('msg'))[:120]}")
    return r


def find(lst, **kw):
    for item in lst or []:
        if all(item.get(k) == v for k, v in kw.items()):
            return item
    return None


# ---- 数据源 进件Oracle（容器 gvenzl/oracle-free，见 docker/oracle-free/README.md）----
DB_PAYLOAD = {
    "name": DB_NAME,
    "description": f"进件业务真库（容器 Oracle FREEPDB1，{JDBC_HOST}:{JDBC_PORT}）",
    "type": "ORACLE",
    "url": JDBC_URL,
    "username": ORA_USER, "password": ORA_PASSWORD,
    "admins": ["admin"], "viewers": ["admin"],
}
dbs = call("GET", "/api/semantic/database/getDatabaseList")
db = find(dbs.get("data") if isinstance(dbs.get("data"), list) else [], name=DB_NAME)
if db:
    DB_PAYLOAD["id"] = db.get("id")
    db_action = "updated"
else:
    db_action = "created"
call("POST", "/api/semantic/database/createOrUpdateDatabase", DB_PAYLOAD)
dbs = call("GET", "/api/semantic/database/getDatabaseList")
db = find(dbs.get("data") if isinstance(dbs.get("data"), list) else [], name=DB_NAME) or {}
DB_ID = db.get("id")
if not DB_ID:
    raise SystemExit("数据源创建/更新失败")
print("datasource", DB_NAME, "id:", DB_ID, f"({db_action})")


def list_all_models():
    out = []
    for dom in ("1", "2", "3", "4", "5"):
        r = call("GET", f"/api/semantic/model/getModelList/{dom}")
        out.extend(r.get("data") or [])
    return out


DIM_RENAMES = {
    "HX_ORG_CUS_ID": "客户号",
    "CREATE_TIME": "进件时间",
    "UPDATE_TIME": "更新时间",
    "AMOUNT": "放款金额",
    "TASK_ID": "放款任务号",
}


def ensure_model(name, table):
    model = find(list_all_models(), name=name)
    if not model:
        r = call("POST", f"/api/semantic/datasourceMetadata/{DB_ID}/model", {
            "name": name, "bizName": table, "description": "进件业务模型（容器 Oracle 真库）",
            "domainId": 1, "table": table})
        model = r.get("data") or {}
        if not model.get("id"):
            model = find(list_all_models(), name=name) or {}
    mid = model.get("id")
    if not mid:
        raise SystemExit(f"模型创建失败: {name} -> {model}")
    detail = (call("GET", f"/api/semantic/model/getModel/{mid}")["data"] or {}).get("modelDetail") or {}
    for dim in detail.get("dimensions") or []:
        if dim.get("bizName") in DIM_RENAMES:
            dim["name"] = DIM_RENAMES[dim["bizName"]]
            dim["description"] = DIM_RENAMES[dim["bizName"]]
    body = {"id": mid, "name": name, "bizName": table,
            "description": "进件业务模型（容器 Oracle 真库）",
            "domainId": model.get("domainId", 1), "databaseId": DB_ID,
            "modelDetail": detail}
    call("POST", "/api/semantic/model/updateModel", body)
    print(f"model {name} id={mid}")
    return mid


M_CREDIT = ensure_model("进件授信申请", MODEL_CREDIT)
M_LOAN = ensure_model("进件放款申请", MODEL_LOAN)

# ---- join 关系：授信申请.HX_ORG_CUS_ID 左连接 放款申请.HX_ORG_CUS_ID ----
DESIRED_RELA = {
    "joinType": "left",
    "joinConditions": [{"leftField": "HX_ORG_CUS_ID", "rightField": "HX_ORG_CUS_ID",
                        "operator": "="}],
}
relas = call("GET", "/api/semantic/modelRela/list?domainId=1")["data"] or []
rela = next((r for r in relas
             if (r.get("fromModelId"), r.get("toModelId")) == (M_CREDIT, M_LOAN)), None)
if not rela:
    call("POST", "/api/semantic/modelRela", {
        "domainId": 1, "fromModelId": M_CREDIT, "toModelId": M_LOAN, **DESIRED_RELA})
    print("modelRela credit->loan created")
else:
    cur_conds = [{k: (c or {}).get(k) for k in ("leftField", "rightField", "operator")}
                 for c in (rela.get("joinConditions") or [])]
    if (rela.get("joinType") == DESIRED_RELA["joinType"]
            and cur_conds == DESIRED_RELA["joinConditions"]):
        print("modelRela credit->loan exists")
    else:
        call("PUT", "/api/semantic/modelRela", {
            "id": rela["id"], "domainId": 1, "fromModelId": M_CREDIT, "toModelId": M_LOAN,
            **DESIRED_RELA})
        print("modelRela credit->loan updated")

# ---- 数据集 进件数据集 ----
DATASET_PAYLOAD = {
    "name": DATASET_NAME, "bizName": "intake_data_set",
    "description": "进件业务数据集（容器 Oracle 真库：授信申请左连接放款申请）",
    "domainId": 1, "typeEnum": "DATASET",
    "dataSetDetail": {"dataSetModelConfigs": [
        {"id": M_CREDIT, "includesAll": True},
        {"id": M_LOAN, "includesAll": True},
    ]},
}


def find_dataset():
    for dom in ("1", "5"):
        for d in call("GET", f"/api/semantic/dataSet/getDataSetList?domainId={dom}")["data"] or []:
            if d.get("name") == DATASET_NAME:
                return d
    return None


ds = find_dataset()
if ds:
    call("PUT", "/api/semantic/dataSet", {"id": ds["id"], **DATASET_PAYLOAD})
    print("进件数据集 updated id:", ds["id"])
else:
    call("POST", "/api/semantic/dataSet", DATASET_PAYLOAD)
    ds = find_dataset()
    if not ds:
        raise SystemExit("数据集创建失败")
    print("进件数据集 created id:", ds["id"])

print("done.")
