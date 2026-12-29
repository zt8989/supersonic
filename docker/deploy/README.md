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
# 或一次全建：把上面服务名去掉；标准 Docker 平台用 docker compose（命令等价）
```

国内 podman-compose 1.6.0 已知 quirk（build 未带 `-f` 自定义 dockerfile，报 "no Containerfile or Dockerfile specified"）时，回退直接 build：

```bash
podman build --layers -t docker.io/library/supersonic-standalone:local -f docker/Dockerfile.standalone .
podman build --layers -t docker.io/library/supersonic-webapp:local     -f docker/Dockerfile.webapp .
```

镜像源 ARG 默认官方；国内值经 `docker/build.env` 注入（build.env 只含公共镜像源地址等非机密项，不含任何密码/secret）。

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
- `supersonic-pg`：宿主 `${PG_HOST_PORT:-15432}` 供管理；应用走内网。
- 全部容器 `restart: "no"`（按需启停，不自动重启）；PG 数据在 named volume（物理卷名沿用既有部署的数据卷，保数据连续）。
- webapp 反代目标由 `BACKEND_HOST`/`BACKEND_PORT` 注入（默认 `supersonic-app:9080`，服务名中性）；DNS resolver 由容器启动时自动探测 `/etc/resolv.conf`（Docker=127.0.0.11，Podman netavark=网关 IP），需要时用 `NGX_RESOLVER` 覆盖。

## 3. 多实例验收

```bash
cd docker/deploy
cp .env.example .env.19089   # 改 COMPOSE_PROJECT_NAME / WEB_HOST_PORT / PG_HOST_PORT，填机密
podman compose --env-file .env.19089 -f docker-compose-accept-template.yml -p supersonic-acc19089 up -d
```

实例间容器/卷/网络按项目名隔离；端口全部参数化，互不干扰。
