"""fixture 脚本共享的 .env 加载器（环境参数化核心）。

读取顺序：进程环境变量 > env 文件 > 内置默认值（本机 profile）。
env 文件定位：环境变量 E2E_ENV_FILE 指定；缺省为仓库根 .env.e2e（本机 profile）。
podman profile：E2E_ENV_FILE 指向 scripts/e2e/fixtures/.env.podman。

环境参数键（全部可缺省，缺省值 = 本机部署）：
  FIXTURE_DB_URL          host 侧 JDBC（make_local_tables 建表/灌数据）
  FIXTURE_DB_USER         host 侧 DB 用户
  FIXTURE_DB_PASSWORD     host 侧 DB 密码
  DATASOURCE_JDBC_URL     实例侧视角的数据源 JDBC（容器间走服务名，宿机走 127.0.0.1）
  DATASOURCE_NAME         实例数据源名称
  LLM_BASE_URL_INSTANCE   实例侧视角的 LLM 网关（chat model 的 baseUrl）
  LLM_API_KEY             LLM 网关 apiKey
  LLM_MODEL_NAME          LLM 网关模型名
  CHAT_MODEL_NAME         实例中承载 LLM 的 chat model 名称（发现/创建用）
"""
import os

DEFAULTS = {
    "FIXTURE_DB_URL": "jdbc:postgresql://127.0.0.1:5432/postgres",
    "FIXTURE_DB_USER": "postgres",
    "FIXTURE_DB_PASSWORD": "postgres",
    "DATASOURCE_JDBC_URL": "jdbc:postgresql://127.0.0.1:5432/postgres",
    "DATASOURCE_NAME": "local-pg",
    "LLM_BASE_URL_INSTANCE": "http://127.0.0.1:3425/v1",
    "LLM_API_KEY": "magpie",
    "LLM_MODEL_NAME": "auto/glm-5.3-flash",
    "CHAT_MODEL_NAME": "magpie",
}


def load_env_file(path):
    """KEY=VALUE 简易解析；返回 dict（不覆盖进程环境）。"""
    values = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, _, value = line.partition("=")
            values[key.strip()] = value.strip()
    return values


def get_cfg():
    """返回合并后的配置 dict：进程环境 > env 文件 > 默认值。"""
    env_file = os.environ.get("E2E_ENV_FILE")
    if not env_file:
        # 默认仓库根 .env.e2e（本文件位于 scripts/e2e/fixtures/，需上跳三级到仓库根）
        env_file = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "..", ".env.e2e")
    file_values = {}
    if os.path.exists(env_file):
        file_values = load_env_file(env_file)
    cfg = dict(DEFAULTS)
    for k in cfg:
        if k in file_values:
            cfg[k] = file_values[k]
        if k in os.environ:
            cfg[k] = os.environ[k]
    cfg["_env_file"] = env_file
    return cfg
