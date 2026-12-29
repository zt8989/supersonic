# 容器 Oracle（进件业务真库）

本机「进件」业务数据源使用容器化 Oracle 真库（`gvenzl/oracle-free:23-slim`，官方 Oracle Free 发行镜像），
替代原生 Oracle XE：独立容器、独立库、持久卷、按需启动（`restart:"no"`，不随 podman 自启）、无需 UAC，
且**不占用/不影响本机 9080 supersonic 实例**（Oracle 宿主端口默认 15216）。

## 1. 启动 / 停止 / 生命周期

```bash
cd docker/oracle-free
cp .env.example .env        # 必填：把 ORACLE_PASSWORD / MWEIS_SCHEMA_PASSWORD 的 <...> 占位替换为真实口令
                            #       其余项（镜像源/端口/卷名/容器名/PDB）可按需修改
                            # 注意：.env 含真实口令且已 gitignore，不入库
podman-compose -f docker-compose.oracle-free.yml up -d     # 或 docker compose -f ... up -d
podman logs -f supersonic-oracle          # 等待 "DATABASE IS READY TO USE" 与
                                          # "MWEIS intake schema ready"（首跑约 3-6 分钟）
```

- **持久卷**：命名卷 `supersonic-oracle-data`（oradata 全量数据）。容器删除/重建后数据仍在；
  `podman volume rm` 才会真正清库（清库后下次启动会重新跑 initdb 初始化）。
- **按需启动（owner 2026-12-29 修订）**：`restart: "no"`，不随 podman 自启；用前 `podman start supersonic-oracle`（或 `podman compose up -d`），用完 `podman stop supersonic-oracle`。
- **停止**：`podman-compose -f docker-compose.oracle-free.yml down`（保留卷，数据不丢）。
- **容器内直连验证**：

```bash
podman exec -it supersonic-oracle sqlplus -s mweis/<MWEIS密码>@localhost:1521/FREEPDB1
SQL> SELECT COUNT(*) FROM MWEIS_CREDIT_APPLY;   -- 期望 10
SQL> SELECT COUNT(*) FROM MWEIS_LOAN_APPLY;     -- 期望 10
```

- 已知 quirk：podman-compose 1.6.0 在 **build** 时丢 `-f` 自定义 dockerfile；本 compose 无 build 段，
  不受影响。若你的环境 podman-compose 有其他问题，用 `docker compose` 等价命令即可。

## 2. 参数（.env；密码必填无默认值，其余全部有默认值；国内镜像源只经此注入）

| 变量 | 默认 | 说明 |
|---|---|---|
| `ORACLE_IMAGE` | `gvenzl/oracle-free:23-slim` | 镜像；默认官方 docker.io 源。国内加速示例：`docker.m.daocloud.io/gvenzl/oracle-free:23-slim` |
| `ORACLE_HOST_PORT` | `15216` | 宿主端口（9080 为本机 supersonic 实例占用，Oracle 必须另用端口） |
| `ORACLE_PDB` | `FREEPDB1` | 传给 initdb 脚本的 PDB 名（compose 已转发进容器） |
| `ORACLE_VOLUME` | `supersonic-oracle-data` | 持久卷名 |
| `ORACLE_CONTAINER` | `supersonic-oracle` | 容器名 |
| `ORACLE_PASSWORD` | 无（必填） | SYS 密码；`<SYS密码>` 占位替换为真实口令，未设置时 compose 报错 |
| `MWEIS_SCHEMA_PASSWORD` | 无（必填） | 进件 schema（MWEIS）密码；`<MWEIS密码>` 占位替换为真实口令；须与 fixture 脚本 `ORACLE_MWEIS_PASSWORD` 一致 |

## 3. 进件 schema（首跑自动初始化，脚本幂等）

`initdb/01-mweis-intake-schema.sh` 在**首次建库后自动执行一次**（标记随持久卷保存）；
脚本幂等（建用户/建表分别捕获 ORA-01920/ORA-00955，种子 INSERT 按主键 `WHERE NOT EXISTS`），
可直接对已初始化的 PDB 重跑，不报错、不产生重复行。

- 用户 `MWEIS`（在默认 PDB `FREEPDB1` 内，环境变量 `ORACLE_PDB` 可覆盖，compose 已转发）；
- 表 `MWEIS_CREDIT_APPLY`（授信进件申请：HX_ORG_CUS_ID/CREATE_TIME/UPDATE_TIME/...）
  与 `MWEIS_LOAN_APPLY`（放款任务：HX_ORG_CUS_ID/AMOUNT/TASK_ID/...）；
- 确定性种子数据各 10 行。按 owner 案例 SQL 口径（WHERE 限定 t2 授信表 CREATE_TIME ∈
  [2026-12-01, 2026-12-02)，ANSI join 中未限定列按左表优先解析）的**预期聚合结果**：
  update_day=2026-12-01, create_day=2026-12-01, credit_apply_cnt=7,
  loan_apply_cnt=7, loan_apply_amount=300000, credit_apply_cust_cnt=5
  （12-01 五笔授信 C1001-C1005；按客户号连接放款：C1001→T-1001 50000+T-1002 30000，
  C1002→T-1003 80000+T-1008 15000，C1003→T-1004 45000+T-1010 10000，C1004→T-1005 70000，
  C1005 无放款 TASK_ID 为 NULL 不计数；共 8 行连接结果、7 个非空任务、合计 300000、5 个客户；
  其他日期授信：C1006 11-28、C1001 11-28、C1007 12-02、C1002 12-02、C1008 12-03 不满足 WHERE 被过滤）。

## 4. 业务数据源切换（本机 supersonic 实例）

```bash
# 容器 Oracle 就绪后，向本机 supersonic 实例注册「进件Oracle」数据源 + 模型 + 进件数据集
cd scripts/e2e
ORACLE_MWEIS_PASSWORD='<.env 里的 MWEIS_SCHEMA_PASSWORD>' \
ORACLE_JDBC_HOST=localhost \
python3 fixtures/build_oracle_intake_fixture.py --base http://localhost:9080
```

- 幂等可重跑（已有数据源/模型/join 关系/数据集会按本脚本配置回写）。
- **JDBC 主机口径**（`ORACLE_JDBC_HOST`，数据源 URL 为 `jdbc:oracle:thin:@//<host>:15216/FREEPDB1`）：
  - **本机原生 supersonic 实例**（9080 直接跑在宿主机，如本机 Windows 开发）：设
    `ORACLE_JDBC_HOST=localhost`，由宿主 JVM 直连映射端口 15216；
  - **容器内 supersonic 实例**（如 e2e podman 栈）：用 `ORACLE_JDBC_HOST=host.docker.internal`
    （脚本默认值）；Windows/macOS 容器默认可解析该域名，Linux 原生 docker/rootless podman 需在
    容器上加 `extra_hosts: ["host.docker.internal:host-gateway"]`（或 `--add-host
    host.docker.internal:host-gateway`），或改 `ORACLE_JDBC_HOST` 为宿主 IP/容器网络名。
- 模型：「进件授信申请」（MWEIS_CREDIT_APPLY）、「进件放款申请」（MWEIS_LOAN_APPLY），
  按 HX_ORG_CUS_ID 左连接；数据集「进件数据集」。
- 注意：9080 实例当前构建若未含 ORA-00907 修复（commit `94ce23114`），join 查询经语义层仍会
  渲染出表别名 `AS` 而报 ORA-00907；数据源切换本身不受影响，部署修复后构建即可正常出数。

## 5. ORA-00907 修复真库验证（容器 Oracle 直连）

见 [verify/README.md](verify/README.md)：用修复前（`94ce23114^`）与修复后（`94ce23114`）
两个 common jar 分别把 owner 原样 SQL 经方言管线渲染后直连容器 Oracle 执行——
修复前复现 ORA-00907、修复后返回正确聚合。

## 6. 原生 Oracle XE 21c 卸载（本文档只列步骤，未执行）

见 [NATIVE-XE21C-UNINSTALL.md](NATIVE-XE21C-UNINSTALL.md)。**需要 owner 确认 + UAC 提权后执行**，
容器 Oracle 验证通过并可替代原生 XE 后再动手。
