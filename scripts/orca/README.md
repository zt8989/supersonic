# scripts/orca —— Orca worktree setup hook（supersonic）

新建 Orca worktree 时自动把「一键跑测试」需要的环境准备齐：复制/派生 gitignored env、装前端依赖、装 e2e 依赖、核对后端工具链。幂等可重跑：

```bash
bash scripts/orca/setup-worktree.sh   # 任意 worktree 内可手动重跑（Windows 在 Git Bash 里跑；未注入 ORCA_ROOT_PATH 时自动用 git worktree list 兜底定位主检出）
```

## 组成

| 文件 | 作用 |
| --- | --- |
| `../../orca.yaml`（仓库根） | Orca setup hooks 入口：`scripts.setup` 调用下面的脚本 |
| `setup-worktree.sh` | hook 本体：env 补缺+端口派生 → webapp pnpm 安装 → e2e 依赖 → 后端检查 → 汇总 |
| `worktree-setup.conf` | 仓库级参数（env 文件清单、端口段、node/pnpm/java/浏览器候选、锁文件清单），跨机器通用 |
| `setup.local.conf`（gitignored，可选） | 机器差异覆盖（bash 片段）：`ORCA_SETUP_NODE_BIN`、追加 `ORCA_SETUP_PORT_EXCLUDE` / `ORCA_SETUP_ENV_FILES`、`JAVA_HOME` 等 |

## 触发与批准（Orca 侧）

- 触发：`orca worktree create`（默认 `--setup inherit`，跟随仓库在 Orca 项目设置里的 setupRunPolicy；本仓库为 run-by-default）。
- 批准：orca.yaml 的 setup 命令首次生效需批准一次——创建 worktree 时在 Orca 弹窗里 approve，或创建时显式 `--setup run`（本次视为已批准）。setup 命令串内容变更后需重新批准。
- 跳过：`orca worktree create --setup skip`。

## hook 做了什么

1. **env 补缺 + 派生**：从主检出（`ORCA_ROOT_PATH`）把 `.env.e2e`、`docker/deploy/.env` 复制到新 worktree（只补缺不覆盖），并把会与主 dev 冲突的端口/库名/compose 项目名按 worktree 派生成唯一值（端口段见 conf；绝不占用 9080 主栈与其数据卷）。本 worktree 起实例一律用 `docker/deploy/docker-compose-accept-template.yml`。结果写入 worktree 根的 `WORKTREE_ENV.md`（含派生值与清理命令）。
2. **前端依赖**：node 18.20.7 + pnpm 9（查找顺序见下「工具链查找」）→ `webapp` 内 `pnpm install --offline --frozen-lockfile`；离线失败（缓存缺包）才联网重试；锁文件被安装改动则 `git restore` 还原。
3. **e2e 依赖**：`scripts/e2e` 的 `package-lock.json` 与 `node_modules` 都被 gitignore——lock 缺失先从主检出补拷再 `npm ci --prefer-offline`；playwright chromium 按 `.env.e2e` 的 `E2E_CHROME_PATH` 决定是否核对（浏览器缓存按用户共享）。
4. **后端检查**：mvn/java 在 PATH（或 `JAVA_HOME` 候选）即 PASS（Maven 依赖走共享 `~/.m2`，无需按 worktree 安装）。
5. **汇总**：逐步耗时/结果表 + 派生端口只读冲突核对（本机回环探测 + `docker ps`，只读）。

失败不静默：任一步 FAIL 时脚本非 0 退出并在汇总里点名，但不会阻断 worktree 创建；修完重跑脚本即可（幂等）。

## 与一键测试入口 `scripts/test-all.sh` 的分工

本 hook 是**唯一**的环境/依赖准备入口（不再有第二套 `scripts/worktree-setup.sh`）；测试执行与门禁判定统一走仓库根的 `scripts/test-all.sh`（Windows：`scripts\test-all.cmd`）：

| 阶段 | 入口 | 说明 |
| --- | --- | --- |
| 环境/依赖准备 | 本 hook（`orca.yaml` 自动触发；手动：`bash scripts/orca/setup-worktree.sh`） | env 补缺 + 端口派生 + webapp pnpm 安装 + `scripts/e2e` 依赖 + 后端检查 |
| `prepare` | `bash scripts/test-all.sh prepare` | 直接委托本 hook（同一个脚本），不重复安装依赖 |
| 测试/门禁 | `bash scripts/test-all.sh unit \| integration \| smoke \| gate` | 角色分层 + 时长门禁对照（SOUL §4）；默认复用 hook 装好的 `node_modules`（缺失才装，`--install` 可强制重装） |
| e2e | `bash scripts/test-all.sh e2e`（验收助手；编码 worker 禁跑） | 容器栈宿主端口缺省取本 hook 派生写入 `.env.e2e` / `docker/deploy/.env` 的值（即本 worktree 唯一端口），仍绝不占用 9080 |

两侧零硬编码：端口/路径/镜像源全部经 conf/环境变量注入；本 hook 的 conf（`worktree-setup.conf` + gitignored `setup.local.conf`）是 worktree 端口派生的单一来源，`test-all.sh` 只读取其产物，不另搞一套派生。

## 环境变量（Orca 注入，脚本依赖）

- `ORCA_WORKTREE_PATH` = 本 worktree 绝对路径；`ORCA_ROOT_PATH` = 主检出绝对路径；
- `ORCA_WORKSPACE_NAME` / `ORCA_WORKSPACE_ID` = 工作区名/ID。

手动重跑时（未经 Orca 注入）：`ORCA_WORKTREE_PATH` 缺省取当前目录；`ORCA_ROOT_PATH` 缺省用 `git worktree list --porcelain` 的首个条目（主检出）兜底；两者都不可用则主检出步骤 WARN、只装依赖不做 env 补缺。

Windows 上这两个路径的注入值可能是 `C:\...`、`C:/...` 或 `/c/...` 任一写法，脚本统一归一（`norm_path`：反斜杠→`/`、盘符→msys `/c/...`、去尾斜杠）后再比较/使用，含空格路径全程加引号。

## 跨平台（Windows / Git Bash）

**前提**：Windows 需装 Git for Windows（自带 Git Bash：`bash`、`sed`、`grep`、`sha256sum`、`mktemp`、`/dev/tcp` 均随其提供）。脚本不需要 WSL，也不改系统环境变量。

**orca.yaml 如何调起 bash**：Windows 上 Orca 的 setup runner 默认用 cmd 家族（把 `scripts.setup` 写进 `.cmd` 用 cmd.exe 执行；除非项目设置 `terminalWindowsShell` 指向 Git Bash），所以命令串必须 cmd / PowerShell / POSIX sh 都合法。orca.yaml 用：

```
scripts.setup: git -c "alias.orcaSetup=!bash scripts/orca/setup-worktree.sh" orcaSetup
```

`git -c alias.X=!<cmd> X` 的 `!` alias 由 Git 自带 sh 执行，Git for Windows 的 `/usr/bin/bash` 必在其 PATH 内——因此在 cmd.exe、PowerShell、Git Bash、macOS/Linux sh 下都能可靠找到 bash，不依赖用户 PATH 里有没有配 Git Bash，也不会被 `C:\Windows\System32\bash.exe`（WSL 存根）抢先。前提是 `git` 在 PATH（仓库操作本就必需）。

**工具链查找（不写死本机路径）**：

- node：`ORCA_SETUP_NODE_BIN`（目录或 `node.exe` 全路径，来自环境变量或 gitignored `scripts/orca/setup.local.conf`）→ nvm（POSIX `~/.nvm/versions/node/vX.Y.Z/bin`、nvm-windows `$NVM_HOME/vX.Y.Z`）→ `$NODE_HOME` → `ORCA_SETUP_NODE_CANDIDATE_DIRS`（默认 `$HOME/apps/node18 $HOME/apps/nodejs18 $HOME/apps/node`）→ 系统 PATH / `where node` 兜底。命中目录里找 `node` / `node.exe` / `bin/node`。
- pnpm：node 目录内 `pnpm` / `pnpm.cmd` / `pnpm.exe` → PATH（含 `.cmd` 后缀）→ 退化 `corepack pnpm`（`corepack` / `corepack.cmd`）。Windows 只装了 `.cmd` 时也会被解析。
- npm（e2e）：`npm` / `npm.cmd` / `npm.exe`；playwright 可执行文件认 `node_modules/.bin/playwright`、`.cmd`、`.exe` 任一。
- 后端：`JAVA_HOME` 已设则不动；未设时按 `ORCA_SETUP_JAVA_CANDIDATE_DIRS`（默认 `$HOME/apps/jdk-17 $HOME/apps/jdk17 $HOME/apps/java-17`）找候选；`mvn`/`java` 同样补 `.cmd`/`.exe` 后缀查找。
- 浏览器：`.env.e2e` 的 `E2E_CHROME_PATH` 非空且文件存在 → 跳过自带 chromium 核对；为空/文件不存在时按 `ORCA_SETUP_BROWSER_CANDIDATES`（macOS/Chrome、Linux chromium、Windows Chrome/Edge 默认安装位置）只做**提示**（不写回 `.env.e2e`；要复用可把它写进主检出 `.env.e2e` 或 setup.local.conf）。

**Windows 下容错**：`chmod` 等 POSIX-only 操作失败只告警不中断（Windows 直接 SKIP，避免改动工作区文件模式）；复制来的 env 文件 CRLF 行尾归一为 LF（`tr` 二进制安全；MSYS 的 sed/grep 为文本模式会吞 CR，归一后派生改写才可靠；取值另去 `\r` 兜底）；`git worktree list` 等路径输出按 Windows 写法归一。

**已知限制**：

- 需 Git Bash 的 bash/工具链；没装 Git for Windows 的机器 hook 会在 orca.yaml 那步就失败（Orca 不阻断 worktree 创建，日志有记录）——在 Git Bash 里手动跑 `bash scripts/orca/setup-worktree.sh` 前先装 Git for Windows。
- 端口占用探测依赖 bash 的 `/dev/tcp`（Git Bash、macOS/Linux bash 均支持）；不支持的极简 sh 下本机探测恒判「不忙」，仍有排除表与 docker 侧核对兜底。
- cmd 若开了延迟展开（DelayedExpansion）会吃掉命令串里的 `!`，导致 `git -c alias...` 失败；正常默认 cmd 不开。
- 浏览器候选只做提示，不自动改写 `.env.e2e`。
- node/java 候选目录按空格分词（conf 里是空白分隔的列表），所以 `$HOME` 含空格（如 `C:/Users/John Doe`）时候选目录会失效，退回 PATH / `where node` 兜底并告警；这类机器请在 `setup.local.conf` 直接设 `ORCA_SETUP_NODE_BIN` / `JAVA_HOME`。
- 未在「原生 cmd 下的真实 Orca worktree 创建」场景做过真机端到端验证（受纪律限制不真实创建 Orca worktree）；已用 Git Bash 语法 + PATH 打桩在临时目录模拟验证（见下）。

## 本机差异示例（`scripts/orca/setup.local.conf`，gitignored 不入库）

```bash
# Windows
ORCA_SETUP_NODE_BIN="C:/Users/<user>/apps/node18"        # 目录或 node.exe 全路径均可；最高优先级
export JAVA_HOME="C:/Users/<user>/apps/jdk-17"
ORCA_SETUP_PORT_EXCLUDE="$ORCA_SETUP_PORT_EXCLUDE 3425"  # 追加本机常驻共享服务端口
ORCA_SETUP_NODE_CANDIDATE_DIRS="$HOME/apps/node18 $HOME/apps/nodejs18"

# macOS / Linux
export ORCA_SETUP_NODE_BIN="$HOME/.nvm/versions/node/v18.20.7/bin"
```

路径用 `/` 或 `\\` 都行（脚本归一）；值里带空格请用引号（如 `ORCA_SETUP_NODE_BIN="/c/Program Files/nodejs"`）。

## 自测（不跑 e2e、不创建 Orca worktree、不碰 9080/容器）

```bash
bash -n scripts/orca/setup-worktree.sh          # 语法检查（Git Bash / POSIX bash 均可）
# 临时目录模拟：假主检出 + 假 worktree（含空格路径）+ 假 env（CRLF）+ PATH 打桩 pnpm/npm/mvn/docker，
# 设置 ORCA_WORKTREE_PATH/ORCA_ROOT_PATH 跑两次，核对派生值、幂等、CRLF 归一为 LF 后取值语义保留、.cmd 工具解析、退出码 0
```

机器差异（node 路径、额外排除端口、额外 env 文件、JAVA_HOME）一律走 `setup.local.conf` 或环境变量，不入库。
