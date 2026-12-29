# 原生 Oracle XE 21c 卸载步骤与前置检查（**未执行**，等 owner 确认 + UAC）

> 状态：**仅文档**。卸载 Windows 原生 Oracle XE 21c 需要 UAC 管理员提权，且不可逆；
> 按任务约定由 owner 确认后执行（或由 owner 授权的后续任务执行）。
> 前提：容器 Oracle（`docker/oracle-free`）已验证通过，且业务数据源已切换/可用。

## 前置检查（卸载前逐项确认）

1. **数据已迁移/不再依赖**：
   - 确认原生 XE 上没有仍在使用的业务 schema：`sqlplus / as sysdba` 后
     `SELECT username FROM dba_users WHERE oracle_maintained='N';`，
     与 owner 逐个确认（尤其 MWEIS 等进件相关 schema 是否已有容器 Oracle 对应库）。
   - 需要保留的 schema 先 expdp 导出 dump（`directory` 用 DATA_PUMP_DIR）。
2. **无服务依赖**：
   - `Get-Service Oracle*`：确认除 `OracleServiceXE`/`OracleOraDB21Home1TNSListener` 外
     没有别的 Oracle 相关服务被其他应用引用；
   - 检查本机 supersonic 实例与任何脚本/计划任务里是否还有
     `jdbc:oracle:thin:@//localhost:1521/XE` 连接串（应已全部切到容器 Oracle 15216）。
3. **容器 Oracle 冒烟通过**：`docker/oracle-free` 按需启动（`restart:"no"`，不随 podman 自启），
   手动启动后 `MWEIS` 两张表可查、进件数据集出数正常。
4. **备份清单**：记录 `Oracle21cHome` 路径（默认 `C:\app\<user>\product\21c\dbhomeXE`）、
   数据文件位置（默认 `C:\app\<user>\oradata\XE`）、dump 导出文件已复制到 XE 之外。

## 卸载步骤（owner 确认 + UAC 后）

1. 以管理员 PowerShell（UAC）执行；先停止监听与服务：
   ```powershell
   Set-Service OracleOraDB21Home1TNSListener -StartupType Disabled
   Stop-Service OracleOraDB21Home1TNSListener
   Stop-Service OracleServiceXE
   ```
2. 使用官方卸载工具（推荐，清理注册表/服务/目录）：
   - 进入 `dbhomeXE\deinstall` 双击 `deinstall.bat`（触发 UAC），按提示回车确认
     （默认识别 XE 单实例）；
   - 工具会删除服务、监听、DBHome 与 oradata，并生成 `deinstall_resp.xml` 备查。
3. 若官方工具不可用，走「设置 → 应用 → Oracle Database 21c Express Edition → 卸载」，
   再手动删除残留目录（`dbhomeXE`、`oradata\XE`、`C:\Program Files\Oracle`、
   `C:\ProgramData\Oracle`）与 PATH 中的 Oracle 条目。
4. 收尾检查：
   ```powershell
   Get-Service Oracle*            # 应无 OracleServiceXE / 监听
   sc.exe query OracleServiceXE   # 应返回 1060（服务不存在）
   ```
   环境变量 `ORACLE_HOME`/`TNS_ADMIN` 若存在则删除；重启一次确认无残留服务报错。

## 回滚

容器 Oracle 持续可用即可回滚无虞；若卸载后发现还有隐性依赖，可用导出的 dump
在容器 Oracle（impdp）重建，或重装 XE（安装包保留在原始下载位置）。
