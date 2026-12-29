# SuperSonic 部署栈（前后端构建分离 + 运行分离）

本目录是部署用 compose 的**仓库内唯一定义**（9080 等宿主端口只是 `.env` 可覆盖的默认值，命名一律中性不带端口）：

| 文件 | 用途 |
| --- | --- |
| `docker-compose-deploy.yml` | 部署栈：PG + 应用容器 + webapp nginx（对外入口） |
| `docker-compose-accept-template.yml` | 多实例验收模板（全参数化） |
| `.env.example` | env 模板（非机密默认值；真实密码/secret 只进本地 `.env`，不入 git） |

镜像构建定义在仓库 `docker/`（`Dockerfile.standalone` 后端镜像、`Dockerfile.webapp` 前端 nginx 镜像、`docker-compose.build.yml`、`build.env`），部署机器不再保留构建定义，只需镜像制品 + 本目录 compose。

## 1. 构建两个镜像（前后端分别独立构建）

在**仓库根目录**执行（详见 `docker/docker-compose.build.yml` 头注释）：

```bash
# 仅后端镜像（默认 tag docker.io/library/supersonic-standalone:local）
podman compose --env-file docker/build.env -f docker/docker-compose.build.yml build supersonic-standalone
# 仅前端镜像（默认 tag docker.io/library/supersonic-webapp:local）
podman compose --env-file docker/build.env -f docker/docker-compose.build.yml build supersonic-webapp
# 或一次全建：把上面服务名去掉；标准 Docker 平台用 docker compose（命令等价）：
docker compose --env-file docker/build.env -f docker/docker-compose.build.yml build
```

podman-compose 1.6.0 已知 quirk（会把 `build.dockerfile` 相对路径二次拼接到 context 上，误找 docker/docker/…），podman 构建时回退直接 build：

```bash
podman build --layers -t docker.io/library/supersonic-standalone:local -f docker/Dockerfile.standalone .
podman build --layers -t docker.io/library/supersonic-webapp:local     -f docker/Dockerfile.webapp .
```

镜像源 ARG 默认官方；国内值经 `docker/build.env` 注入（build.env 只含公共镜像源地址等非机密项，不含任何密码/secret）。

缓存口径（测试代码 vs 业务代码）：测试源码（Java `**/src/test/**`、前端 `**/__tests__/` 与 `**/*.test.*` 等）已被 `.dockerignore` 排除出构建上下文，且镜像内 maven 用 `-Dmaven.test.skip=true` 不编译测试 —— 纯测试改动不会失效任何层、不触发重新打包；只有业务源码/清单变更才会重建对应模块层及下游层。

## 2. 部署栈启动（默认对外端口 9080，.env 可覆盖）

```bash
cd docker/deploy
cp .env.example .env        # 填 POSTGRES_PASSWORD / SUPERSONIC_JWT_SECRET
podman compose --env-file .env -f docker-compose-deploy.yml up -d
podman compose --env-file .env -f docker-compose-deploy.yml down   # 数据卷保留
# 标准 Docker 平台：docker compose --env-file .env -f docker-compose-deploy.yml up -d
```

拓扑与端口：

- `supersonic-webapp`（nginx）：宿主 `${WEB_HOST_PORT:-9080}` → 容器 80，**唯一对外入口**；静态资源直接服务，API 反代后端。
- `supersonic-app`：不暴露宿主机端口，仅 compose 内网可见。
- `supersonic-pg`：宿主 `${PG_HOST_PORT:-15432}` 供管理；应用走内网；镜像可经 `PG_IMAGE` 覆盖（默认 `docker.io/pgvector/pgvector:0.8.0-pg17`，替换镜像需含 pgvector 扩展，如 `registry.cn-hangzhou.aliyuncs.com/fastgpt/pgvector:0.8.0-pg15`）。
- 全部容器 `restart: "no"`（按需启停，不自动重启）；PG 数据在 named volume（物理卷名中性 `supersonic_pg_data`，存量数据一次性迁移见下节）。
- webapp 反代目标由 `BACKEND_HOST`/`BACKEND_PORT` 注入（默认 `supersonic-app:9080`，服务名中性）；DNS resolver 由容器启动时自动探测 `/etc/resolv.conf`（Docker=127.0.0.11，Podman netavark=网关 IP），需要时用 `NGX_RESOLVER` 覆盖。

## 3. 存量数据卷一次性迁移（旧部署 → 新中性卷名）

物理卷名已全部中性化（`supersonic_pg_data` / `supersonic_app_logs`），默认按**新卷名**启动；若存在带旧后缀的存量数据卷（历史部署），首次切换前做一次迁移即可，后续不再需要。

变量驱动、不写死环境路径；按需覆盖变量即可。前提：旧栈已停（`podman ps` 确认旧 PG 容器已 Exited），避免导出时数据变动：

```bash
cd docker/deploy
# 旧卷名只出现在变量默认值里，不同环境可覆盖
OLD_PG_VOLUME=${OLD_PG_VOLUME:-supersonic_pg_9080_data}
NEW_PG_VOLUME=${NEW_PG_VOLUME:-supersonic_pg_data}
# 库账号/库名同样变量化（与 .env 口径一致，默认值仅为约定名）
POSTGRES_USER=${POSTGRES_USER:-supersonic}
POSTGRES_DB=${POSTGRES_DB:-supersonic}

# 方式 A（推荐）：逻辑迁移 pg_dump → 恢复（跨 PG 大版本也安全）
DUMP_FILE=${DUMP_FILE:-./pg-old.dump}
#   1) 用旧卷临时起一个一次性 PG 容器（挂载点是 PG 官方镜像标准数据目录，非宿主环境路径；
#      数据目录已初始化，镜像不会再跑 initdb，本地套接字免密导出）
podman run --rm -d --name supersonic-pg-migrate \
  -v "${OLD_PG_VOLUME}:/var/lib/postgresql/data" docker.io/pgvector/pgvector:0.8.0-pg17
until podman exec supersonic-pg-migrate pg_isready -U "${POSTGRES_USER}" >/dev/null 2>&1; do sleep 2; done
podman exec supersonic-pg-migrate pg_dump -U "${POSTGRES_USER}" -d "${POSTGRES_DB}" -Fc > "${DUMP_FILE}"
podman rm -f supersonic-pg-migrate
#   2) 起新栈的 PG（新卷），pg_isready 就绪后再把 dump 从宿主变量路径灌回（全程变量，无硬编码路径）
podman compose --env-file .env -f docker-compose-deploy.yml up -d supersonic-pg
PG_CTR=$(podman ps --format '{{.Names}}' | grep 'supersonic-pg' | head -1)
until podman exec "${PG_CTR}" pg_isready -U "${POSTGRES_USER}" >/dev/null 2>&1; do sleep 2; done
podman exec -i "${PG_CTR}" pg_restore -U "${POSTGRES_USER}" -d "${POSTGRES_DB}" --clean --if-exists < "${DUMP_FILE}"
podman compose --env-file .env -f docker-compose-deploy.yml up -d   # 起完整栈
rm -f "${DUMP_FILE}"
```

```bash
# 方式 B：物理卷直接复制（同 PG 大版本、停机窗口内做；数据目录是镜像标准路径，非宿主环境路径）
OLD_PG_VOLUME=${OLD_PG_VOLUME:-supersonic_pg_9080_data}
NEW_PG_VOLUME=${NEW_PG_VOLUME:-supersonic_pg_data}
podman volume export "${OLD_PG_VOLUME}" --output pg-old.tar
podman volume create "${NEW_PG_VOLUME}"
podman volume import "${NEW_PG_VOLUME}" pg-old.tar && rm -f pg-old.tar
# 注意：旧卷若由旧版 PG 镜像创建，PG 大版本不一致时用方式 A。
```

- `app_logs` 卷只存运行日志，无需迁移，新卷直接启用。
- 迁移完成、新栈验证通过后，旧卷可 `podman volume rm <旧卷名>` 清理（先确认不再回滚）。

## 4. 多实例验收

```bash
cd docker/deploy
cp .env.example .env.19089   # 改 COMPOSE_PROJECT_NAME / WEB_HOST_PORT / PG_HOST_PORT，填机密
podman compose --env-file .env.19089 -f docker-compose-accept-template.yml -p supersonic-acc19089 up -d
```

实例间容器/卷/网络按项目名隔离；端口全部参数化，互不干扰。
