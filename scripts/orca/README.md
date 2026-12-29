# scripts/orca —— Orca worktree setup hook（supersonic）

新建 Orca worktree 时自动把「一键跑测试」需要的环境准备齐：复制/派生 gitignored env、装前端依赖、装 e2e 依赖、核对后端工具链。幂等可重跑：

```bash
bash scripts/orca/setup-worktree.sh   # 任意 worktree 内可手动重跑
```

## 组成

| 文件 | 作用 |
| --- | --- |
| `../../orca.yaml`（仓库根） | Orca setup hooks 入口：`scripts.setup` 调用下面的脚本 |
| `setup-worktree.sh` | hook 本体：env 补缺+端口派生 → webapp pnpm 安装 → e2e 依赖 → 后端检查 → 汇总 |
| `worktree-setup.conf` | 仓库级参数（env 文件清单、端口段、node/pnpm 口径、锁文件清单），跨机器通用 |
| `setup.local.conf`（gitignored，可选） | 机器差异覆盖（bash 片段）：`ORCA_SETUP_NODE_BIN`、追加 `ORCA_SETUP_PORT_EXCLUDE` / `ORCA_SETUP_ENV_FILES`、`JAVA_HOME` 等 |

## 触发与批准（Orca 侧）

- 触发：`orca worktree create`（默认 `--setup inherit`，跟随仓库在 Orca 项目设置里的 setupRunPolicy；本仓库为 run-by-default）。
- 批准：orca.yaml 的 setup 命令首次生效需批准一次——创建 worktree 时在 Orca 弹窗里 approve，或创建时显式 `--setup run`（本次视为已批准）。setup 命令串内容变更后需重新批准。
- 跳过：`orca worktree create --setup skip`。

## hook 做了什么

1. **env 补缺 + 派生**：从主检出（`ORCA_ROOT_PATH`）把 `.env.e2e`、`docker/deploy/.env` 复制到新 worktree（只补缺不覆盖），并把会与主 dev 冲突的端口/库名/compose 项目名按 worktree 派生成唯一值（端口段见 conf；绝不占用 9080 主栈与其数据卷）。本 worktree 起实例一律用 `docker/deploy/docker-compose-accept-template.yml`。结果写入 worktree 根的 `WORKTREE_ENV.md`（含派生值与清理命令）。
2. **前端依赖**：node 18.20.7 + pnpm 9（nvm 查找，可被 local conf 覆盖）→ `webapp` 内 `pnpm install --offline --frozen-lockfile`；离线失败（缓存缺包）才联网重试；锁文件被安装改动则 `git restore` 还原。
3. **e2e 依赖**：`scripts/e2e` 的 `package-lock.json` 与 `node_modules` 都被 gitignore——lock 缺失先从主检出补拷再 `npm ci --prefer-offline`；playwright chromium 按 `.env.e2e` 的 `E2E_CHROME_PATH` 决定是否核对（浏览器缓存按用户共享）。
4. **后端检查**：mvn/java 在 PATH 即 PASS（Maven 依赖走共享 `~/.m2`，无需按 worktree 安装）。
5. **汇总**：逐步耗时/结果表 + 派生端口只读冲突核对（本机回环探测 + `docker ps`，只读）。

失败不静默：任一步 FAIL 时脚本非 0 退出并在汇总里点名，但不会阻断 worktree 创建；修完重跑脚本即可（幂等）。

## 环境变量（Orca 注入，脚本依赖）

- `ORCA_WORKTREE_PATH` = 本 worktree 绝对路径；`ORCA_ROOT_PATH` = 主检出绝对路径；
- `ORCA_WORKSPACE_NAME` / `ORCA_WORKSPACE_ID` = 工作区名/ID。

## 跨平台边界

脚本为 bash + POSIX 工具（macOS/Linux 口径；Windows 需 Git Bash 在 PATH，orca.yaml 显式以 bash 调起），未在 Windows 实测。机器差异（node 路径、额外排除端口、额外 env 文件）一律走 `setup.local.conf` 或环境变量，不入库。
