# ORA-00907 修复真库验证（容器 Oracle 直连）

验证 item 40 修复（commit `94ce23114`，`SemanticOracleDialect.allowsAs()` 返回 `false`）在真实 Oracle 上的效果：
owner 原样 SQL（进件数据集 join 模型最终执行 SQL，含 `FROM (SELECT ...) AS t2/t3` 派生表别名 AS）
在**修复前**报 `ORA-00907: missing right parenthesis`，在**修复后**返回正确聚合。

原理：`VerifyOra00907.java` 用与生产 `SqlBuilder`/`SqlDialectFactoryTest` 同口径的方言管线
（Calcite `SqlParser` + `SqlPrettyWriter`，方言取 `SemanticOracleDialect`）把 owner 原样 SQL
重新渲染后，经 JDBC 直连容器 Oracle 执行。同一份代码，仅 classpath 上的 common jar 不同
（修复前/修复后），即可对照。

## 准备 jar（在仓库根目录执行）

```bash
# 临时 worktree 放系统临时目录（${TMPDIR:-/tmp}）；jar 产物放仓库根 target/verify（相对路径，跨平台可用）
WORK_ROOT="${TMPDIR:-/tmp}"
mkdir -p target/verify

# 修复前（94ce23114^，allowsAs 默认 true）——显式检出该 commit 的临时 worktree（不合并）：
git worktree add --detach "$WORK_ROOT/verify-ora00907-prefix" 94ce23114^
(cd "$WORK_ROOT/verify-ora00907-prefix" && mvn -q -pl common package -DskipTests -Dspotless.skip=true)
cp "$WORK_ROOT/verify-ora00907-prefix/common/target/common-1.0.0-SNAPSHOT.jar" target/verify/common-prefix.jar

# 修复后（94ce23114）——显式检出该 commit 的临时 worktree（不合并）：
git worktree add --detach "$WORK_ROOT/verify-ora00907-fix" 94ce23114
(cd "$WORK_ROOT/verify-ora00907-fix" && mvn -q -pl common package -DskipTests -Dspotless.skip=true)
cp "$WORK_ROOT/verify-ora00907-fix/common/target/common-1.0.0-SNAPSHOT.jar" target/verify/common-fixed.jar
```

## 编译与运行（在仓库根目录执行；环境无关，Oracle 地址全部走环境变量）

```bash
# 依赖 classpath 由 Maven 生成（不写死 ~/.m2 的 jar 绝对路径/版本）
mvn -q -pl common dependency:build-classpath -Dmdep.outputFile=target/cp.txt
mvn -q -pl headless/core dependency:build-classpath -DincludeArtifactIds=ojdbc11 \
  -Dmdep.outputFile=target/ojdbc-cp.txt
CP="$(cat common/target/cp.txt)"
OJDBC="$(cat headless/core/target/ojdbc-cp.txt)"

# classpath 分隔符：Linux/macOS 为 ":"；Windows（含 Git Bash 下调用原生 java.exe）为 ";"
SEP=":"
case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) SEP=";" ;; esac

# 编译（-encoding UTF-8：中文 Windows 默认 GBK 下源码含中文注释会报不可映射字符）
javac -encoding UTF-8 -cp "target/verify/common-fixed.jar${SEP}${CP}" \
  -d target/verify/classes docker/oracle-free/verify/VerifyOra00907.java

export ORACLE_JDBC_URL="jdbc:oracle:thin:@//localhost:15216/FREEPDB1"
export ORACLE_MWEIS_USER="MWEIS"
export ORACLE_MWEIS_PASSWORD="<.env 里的 MWEIS_SCHEMA_PASSWORD>"

# 修复前：应打印 "CONTAINS table-alias AS (pre-fix form)" 且 EXEC_FAIL ORA_00907_REPRODUCED
java -cp "target/verify/classes${SEP}target/verify/common-prefix.jar${SEP}${CP}${SEP}${OJDBC}" VerifyOra00907

# 修复后：应打印 "no table-alias AS (fixed form)" 且 EXEC_OK，rows=1、聚合值匹配，VERDICT=FIX_OK
java -cp "target/verify/classes${SEP}target/verify/common-fixed.jar${SEP}${CP}${SEP}${OJDBC}" VerifyOra00907
```

Windows 路径说明：上面的 `SEP` 自动检测适用于 Git Bash（MSYS/MINGW）；若在 cmd/PowerShell 下运行，
classpath 分隔符直接用 `;`，并保持从仓库根目录用相对路径（`target/verify/...`、`common/target/cp.txt` 里
Maven 已写出本机路径）。只有把 POSIX 绝对路径（如 `/c/...`）传给原生 `java.exe` 时才需要
`cygpath -w` 转成 `C:\...`；本流程的 jar 都在仓库内相对路径下，通常无需转换。

（`ORACLE_MWEIS_PASSWORD` 必填、无默认值；缺该环境变量时 `VerifyOra00907` 直接报错退出。）

## 预期输出对照

| | 修复前 jar（94ce23114^） | 修复后 jar（94ce23114） |
|---|---|---|
| 渲染 SQL | 含 `MWEIS_CREDIT_APPLY) AS t2`、`MWEIS_LOAN_APPLY) AS t3` | 表别名无 AS：`MWEIS_CREDIT_APPLY) t2`（WITH 的 AS 保留，列别名无 AS） |
| 执行结果 | `EXEC_FAIL` `ORA error=907`（缺失右括号） | `EXEC_OK` `rows=1`：update_day=2026-12-01，create_day=2026-12-01，credit_apply_cnt=7，loan_apply_cnt=7，loan_apply_amount=300000，credit_apply_cust_cnt=5 |
| 判定 | `ORA_00907_REPRODUCED` | `FIX_OK`（rows=1 且期望聚合值全匹配；否则 `UNEXPECTED_RESULT` 退出码 3） |

预期值与种子数据核对见 [../README.md](../README.md) §3。
