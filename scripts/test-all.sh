#!/usr/bin/env bash
#
# test-all.sh — SuperSonic worktree 一键测试入口（环境无关）
#
# 设计约束（owner 2026-12-29 指示）：
#   - 不硬编码本机路径 / 端口 / 镜像源 / 机器名，一切经 ARG/ENV 注入，缺省值全部可用环境变量覆盖；
#   - 缺依赖/缺工具时给出明确提示并退出，绝不静默失败；
#   - 按 SOUL §4 角色分层：单元/集成/冒烟/提交前总门禁由编码助手跑（时长门禁对照逐层打印），
#     e2e 用例由独立验收助手执行（`e2e` 子命令即该入口；编码 worker 铁律禁跑）。
#
# 与 orca worktree hook 的分工（scripts/orca/setup-worktree.sh，见 scripts/orca/README.md）：
#   - hook 是唯一的环境/依赖准备入口：env 补缺 + worktree 端口派生 + webapp pnpm 安装 +
#     scripts/e2e 依赖 + 后端工具链检查（worktree 创建时由 orca.yaml 自动触发，也可手动重跑）；
#   - 本脚本只负责「跑测试」与门禁判定；`prepare` 直接委托 hook（不重复安装依赖）；
#   - 前端依赖默认复用 hook 装好的 node_modules（缺失才安装，--install 可强制重装）；
#   - e2e 容器栈端口优先取 hook 派生写入 `.env.e2e` / `docker/deploy/.env` 的值，避免与
#     本 worktree 其它实例抢端口，且天然不触碰宿主机 9080 主栈。
#
# 用法:
#   scripts/test-all.sh <command> [options]
#
# 命令:
#   check              依赖预检（只检查，不安装、不跑测试）
#   prepare            环境准备：委托 scripts/orca/setup-worktree.sh（orca worktree hook）；hook 缺失时
#                      回退为「预检 + 安装 webapp 依赖」
#   ---- 角色分层（SOUL §4 门禁表；编码助手可跑，每层打印实测时长 + 门禁对照）----
#   unit               单测层：后端全 reactor mvn test（排除集成类）+ 前端 jest/tsc；限 ≤3min
#   integration        集成层：受影响模块 @SpringBootTest 段（默认 launchers/standalone，--modules 裁剪）；限 ≤5min
#   smoke              冒烟层：核心主链路可执行口径（SQL 解析/方言改写核心模块 + chat-sdk jest）；限 ≤3min
#   gate               提交前总门禁：unit → integration → smoke 聚合退出码；限 ≤10min
#   ---- 兼容入口（旧用法保持可用；口径差异：backend/all 跑全 reactor mvn test 含既有红的
#        @SpringBootTest 集成类、不套用 TEST_ALL_KNOWN_RED 豁免，当前基线必然非 0；
#        需要既有红豁免的门禁请用 unit / gate）----
#   backend [opts]     后端单元测试（mvn test）
#   frontend [opts]    前端测试（webapp 各 package：jest + tsc + build）
#   all                backend + frontend（各自全量，不含 e2e；聚合退出码）
#   ---- e2e（验收助手专用，编码 worker 禁跑）----
#   e2e-prepare        e2e 环境准备（容器引擎预检、scripts/e2e 依赖、.env.e2e 引导、playwright 浏览器）
#   e2e-up             起独立容器栈（独立端口/独立库，一键起；不占用宿主机 9080）
#   e2e-down [--purge] 停容器栈（一键停；--purge 连数据卷一起删）
#   e2e-status         容器栈状态 + 可达性探测
#   e2e [args...]      e2e-prepare + e2e-up + 跑用例（验收助手入口；编码 worker 禁跑，见 README）
#   help               本帮助
#
# integration 选项:
#   --modules <path>   mvn -pl 模块路径裁剪（默认 launchers/standalone；传 launchers 自动映射）
#
# backend 选项:
#   --modules a,b,c    只测指定模块及其上游依赖（映射 mvn -pl ... -am；模块名见根 pom：<module>）
#   --exact            不要 -am（只测指定模块本身，要求上游已 install 到本地仓库）
#   -- args...         透传给 mvn 的额外参数
#   环境变量: TEST_ALL_MVN_ARGS（额外参数）、SPOTLESS_SKIP（默认 true；设 false 对齐 CI 的格式化检查）
#
# frontend 选项:
#   --package <n>      supersonic-chat-sdk | supersonic-fe | all（默认 all）
#   --install          强制重装 webapp 依赖（默认复用已就绪的 node_modules，缺失才装）
#   --skip-install     跳过 webapp 依赖安装（即使缺失也不装，缺依赖会直接报错）
#   --skip-jest        跳过 jest
#   --skip-tsc         跳过 tsc 类型检查
#   --skip-build       跳过 build
#
# 环境变量（全部可选，均有环境无关缺省）:
#   JAVA_CMD/MVN_CMD/NODE_CMD/NPM_CMD   工具命令覆盖（缺省 java/mvn/node/npm）
#   PNPM_BIN                            pnpm 命令覆盖；缺省按 webapp/package.json 的 packageManager
#                                       用 `npx -y pnpm@<固定版本>`（仓库既有约定，见 build-webapp.mjs）
#   TEST_ALL_PNPM_INSTALL_ARGS          pnpm install 参数（默认 --frozen-lockfile）
#   E2E_COMPOSE                         容器 compose 命令串（如 "docker compose" / "podman-compose"）；
#                                       缺省自动探测 docker / podman
#   E2E_WEB_PORT                        容器栈宿主端口（缺省取 .env.e2e 的 E2E_BASE_URL 端口 —— 即 orca hook
#                                       为本 worktree 派生的端口；再缺省 19080。绝不占用 9080）
#   E2E_PG_PORT                         容器栈 PostgreSQL 宿主端口（缺省取 docker/deploy/.env 的 PG_HOST_PORT；
#                                       再缺省 25432）
#   E2E_UP_TIMEOUT                      起栈等待就绪秒数（默认 600）
#   E2E_ENV_FILE                        .env.e2e 路径覆盖（默认 $REPO_ROOT/.env.e2e；影响端口解析与
#                                       e2e-prepare 引导）
#   E2E_STACK_ENV_FILE                  栈环境文件（默认 scripts/e2e/e2e-stack.env，已 gitignore，
#                                       缺失时自动生成 JWT secret / DB 密码）
#   E2E_PROJECT_NAME                    compose 项目名（默认 supersonic-e2e，隔离网络/卷）
#   SUPERSONIC_RELEASE_DIR              独立 release 目录（含 bin/supersonic-daemon.sh）；缺省自动探测
#                                       assembly/build/supersonic-standalone-*，否则给出构建指引
#   E2E_SKIP_BROWSER_INSTALL=1          跳过 playwright chromium 安装
#   SUPERSONIC_JWT_SECRET/E2E_DB_PASSWORD/E2E_DB_NAME/E2E_DB_USER/E2E_PG_IMAGE/E2E_JRE_IMAGE
#                                       容器栈细节覆盖（缺省自动生成/见 scripts/e2e/docker-compose.e2e.yml）
#
# 分层门禁时长（秒，环境可覆盖；判定：>limit 判 FAIL，超 target 但 ≤limit 提示“达限超目标”）:
#   TEST_ALL_UNIT_TARGET / TEST_ALL_UNIT_LIMIT            单测层（默认 180/300：≤3min / 上限 5min）
#   TEST_ALL_INTEGRATION_TARGET / TEST_ALL_INTEGRATION_LIMIT  集成层（默认 300/600：≤5min / 上限 10min）
#   TEST_ALL_SMOKE_TARGET / TEST_ALL_SMOKE_LIMIT          冒烟层（默认 180/300：≤3min / 上限 5min）
#   TEST_ALL_GATE_TARGET / TEST_ALL_GATE_LIMIT            提交前总门禁（默认 600/900：≤10min / 上限 15min）
#   TEST_ALL_INTEGRATION_CLASSES                          集成层测试类名单（缺省自动发现 launchers/standalone 下
#                                                         全部 @SpringBootTest 测试类；空格分隔）
#   TEST_ALL_INTEGRATION_MODULE                           集成层 mvn -pl 模块（默认 launchers/standalone）
#   TEST_ALL_KNOWN_RED                                    既有红阶段名单（空格分隔；默认 "fe-tsc integration"）：
#                                                         这些阶段的失败显式标为 [known-baseline] 并计数，
#                                                         不计入退出码（既有基线、本工作流不修产品代码）
#   TEST_ALL_STRICT=1                                     关闭既有红豁免（所有层严格判定）
#
# 退出码: 0 成功；非 0 失败（预检失败 2，测试失败透传子命令退出码）。

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
WEBAPP_DIR="$REPO_ROOT/webapp"
E2E_DIR="$REPO_ROOT/scripts/e2e"

# ---------- 工具命令（环境变量可覆盖，不硬编码机器路径） ----------
JAVA_CMD="${JAVA_CMD:-java}"
MVN_CMD="${MVN_CMD:-mvn}"
NODE_CMD="${NODE_CMD:-node}"
NPM_CMD="${NPM_CMD:-npm}"
DOCKER_CMD="${DOCKER_CMD:-docker}"
SPOTLESS_SKIP="${SPOTLESS_SKIP:-true}"
TEST_ALL_MVN_ARGS="${TEST_ALL_MVN_ARGS:-}"
TEST_ALL_PNPM_INSTALL_ARGS="${TEST_ALL_PNPM_INSTALL_ARGS:---frozen-lockfile}"
E2E_UP_TIMEOUT="${E2E_UP_TIMEOUT:-600}"
E2E_ENV_FILE="${E2E_ENV_FILE:-$REPO_ROOT/.env.e2e}"
E2E_STACK_ENV_FILE="${E2E_STACK_ENV_FILE:-$E2E_DIR/e2e-stack.env}"
E2E_PROJECT_NAME="${E2E_PROJECT_NAME:-supersonic-e2e}"
E2E_COMPOSE="${E2E_COMPOSE:-}"

# ---------- 日志 ----------
if [ -t 1 ] && [ -z "${NO_COLOR:-}" ]; then
  C_INFO="\033[36m"; C_OK="\033[32m"; C_WARN="\033[33m"; C_ERR="\033[31m"; C_END="\033[0m"
else
  C_INFO=""; C_OK=""; C_WARN=""; C_ERR=""; C_END=""
fi
info() { printf "${C_INFO}[test-all]${C_END} %s\n" "$*"; }
ok()   { printf "${C_OK}[ok]${C_END} %s\n" "$*"; }
warn() { printf "${C_WARN}[warn]${C_END} %s\n" "$*"; }
die()  { printf "${C_ERR}[test-all] 失败:${C_END} %s\n" "$*" >&2; exit "${2:-1}"; }

# ---------- worktree 派生 env 复用（orca hook 的产物，不再写死端口） ----------
# hook（scripts/orca/setup-worktree.sh + scripts/orca/worktree-setup.conf）把 .env.e2e 的
# E2E_BASE_URL 与 docker/deploy/.env 的 PG_HOST_PORT 派生成本 worktree 唯一端口；这里读取同一份
# 派生结果，使 e2e 容器栈绑定的端口与夹具/用例访问的地址自动一致，且绝不占用 9080 主栈。
env_file_kv() { # env_file_kv <file> <key> → 回显值（去 CR 与首尾引号；缺失回显空）
  local f="$1" k="$2" v=""
  [ -f "$f" ] || return 0
  v=$(LC_ALL=C grep -E "^${k}=" "$f" 2>/dev/null | head -n1 | cut -d= -f2- | tr -d '\r')
  case "$v" in
    \"*\") v=${v#\"}; v=${v%\"} ;;
    \'*\') v=${v#\'}; v=${v%\'} ;;
  esac
  printf '%s' "$v"
}
url_port() { # url_port <url> → 回显端口；无端口回显空
  printf '%s' "$1" | sed -n 's#^[a-zA-Z][a-zA-Z0-9+.-]*://[^/:]*:\([0-9][0-9]*\).*#\1#p'
}
resolve_e2e_web_port() {
  local p="${E2E_WEB_PORT:-}" from_file=0
  if [ -z "$p" ]; then
    from_file=1
    p="$(url_port "$(env_file_kv "$E2E_ENV_FILE" E2E_BASE_URL)")"
  fi
  [ -n "$p" ] || p="19080"
  if [ "$p" = "9080" ]; then
    if [ "$from_file" -eq 1 ]; then
      warn "忽略 $E2E_ENV_FILE 里的 9080（主栈端口）→ e2e 容器栈改用 19080（可用 E2E_WEB_PORT 覆盖）。" >&2
    else
      warn "忽略显式 E2E_WEB_PORT=9080（主栈端口）→ e2e 容器栈改用 19080（请指定其它端口）。" >&2
    fi
    p="19080"
  fi
  printf '%s' "$p"
}
resolve_e2e_pg_port() {
  local p="${E2E_PG_PORT:-}" from_file=0
  if [ -z "$p" ]; then
    from_file=1
    p="$(env_file_kv "$REPO_ROOT/docker/deploy/.env" PG_HOST_PORT)"
  fi
  [ -n "$p" ] || p="25432"
  if [ "$p" = "9080" ]; then
    if [ "$from_file" -eq 1 ]; then
      warn "忽略 docker/deploy/.env 里的 PG_HOST_PORT=9080（主栈端口）→ e2e 容器栈 PG 改用 25432（可用 E2E_PG_PORT 覆盖）。" >&2
    else
      warn "忽略显式 E2E_PG_PORT=9080（主栈端口）→ e2e 容器栈 PG 改用 25432（请指定其它端口）。" >&2
    fi
    p="25432"
  fi
  printf '%s' "$p"
}
E2E_WEB_PORT="$(resolve_e2e_web_port)"
E2E_PG_PORT="$(resolve_e2e_pg_port)"

# ---------- 预检 ----------
have() { command -v "$1" >/dev/null 2>&1; }

java_major() {
  "$JAVA_CMD" -version 2>&1 | sed -n 's/.*version "\([0-9][0-9]*\)\..*" .*/\1/p' | head -n 1
}

node_major() {
  "$NODE_CMD" -p process.versions.node 2>/dev/null | sed 's/^\([0-9][0-9]*\).*/\1/'
}

require_java() {
  if ! have "$JAVA_CMD"; then
    die "缺少 Java：请安装 JDK 17+ 并加入 PATH（或用 JAVA_CMD=<路径> 指定）。后端测试/构建需要它。" 2
  fi
  local major; major="$(java_major)"
  [ -n "$major" ] || die "无法解析 java 版本（JAVA_CMD=$JAVA_CMD）。请确认安装的是 JDK 17+。" 2
  [ "$major" -ge 17 ] 2>/dev/null \
    || die "Java 版本过低：检测到 major=$major，本仓库要求 JDK 17+（见根 pom java.version）。" 2
  ok "Java major=$major"
}

require_maven() {
  have "$MVN_CMD" || die "缺少 Maven：请安装 Maven 3.9+ 并加入 PATH（或用 MVN_CMD=<路径> 指定）。" 2
  ok "Maven: $("$MVN_CMD" -v 2>/dev/null | head -n 1)"
}

require_node() {
  if ! have "$NODE_CMD"; then
    die "缺少 Node.js：请安装 Node 18+ 并加入 PATH（或用 NODE_CMD=<路径> 指定）。前端测试/构建需要它。" 2
  fi
  local major; major="$(node_major)"
  [ -n "$major" ] && [ "$major" -ge 18 ] 2>/dev/null \
    || die "Node 版本过低或无法解析：检测到 ${major:-未知}，webapp 构建链验证过的版本是 Node 18+（见 build-webapp.mjs）。" 2
  ok "Node major=$major"
}

# pnpm 版本固定策略与 webapp/scripts/build-webapp.mjs 一致：
# 读 webapp/package.json 的 packageManager（pnpm@x.y.z），优先 PNPM_BIN 覆盖，否则 npx -y pnpm@<固定版本>。
pnpm_pinned_version() {
  "$NODE_CMD" -p "require(process.argv[1]).packageManager || ''" "$WEBAPP_DIR/package.json" 2>/dev/null \
    | sed -n 's/^pnpm@\([0-9][0-9.]*\)$/\1/p'
}

pnpm_run() { # pnpm_run <pnpm args...>（在调用者 cwd 下执行）
  if [ -n "${PNPM_BIN:-}" ]; then
    "$PNPM_BIN" "$@"
  else
    local ver; ver="$(pnpm_pinned_version)"
    [ -n "$ver" ] || die "webapp/package.json 缺少 packageManager: pnpm@x.y.z，无法确定 pnpm 版本（可用 PNPM_BIN=<命令> 指定 pnpm）。" 2
    have npx || die "缺少 npx：pnpm 未在 PATH 且无法通过 npx 引导（或用 PNPM_BIN=<命令> 指定 pnpm）。" 2
    npx -y "pnpm@$ver" "$@"
  fi
}

require_pnpm() {
  if [ -n "${PNPM_BIN:-}" ]; then
    have "$PNPM_BIN" || die "PNPM_BIN=$PNPM_BIN 不在 PATH。" 2
    ok "pnpm (PNPM_BIN): $("$PNPM_BIN" --version 2>/dev/null)"
  else
    local ver; ver="$(pnpm_pinned_version)"
    [ -n "$ver" ] || die "无法从 webapp/package.json 读到 packageManager: pnpm@x.y.z。" 2
    have npx || die "缺少 npx（Node 自带）：需要用它引导固定版本 pnpm@$ver，或用 PNPM_BIN=<命令> 指定本机 pnpm。" 2
    ok "pnpm: 经 npx 使用固定版本 pnpm@$ver（仓库约定；本机 pnpm 版本无关紧要）"
  fi
}

# node>=17 时 umi/webpack 构建链需要 legacy provider（与 build-webapp.mjs 一致）
apply_node_legacy_provider() {
  local major; major="$(node_major)"
  if [ -n "$major" ] && [ "$major" -ge 17 ] 2>/dev/null; then
    case "${NODE_OPTIONS:-}" in
      *--openssl-legacy-provider*) ;;
      *) export NODE_OPTIONS="--openssl-legacy-provider ${NODE_OPTIONS:-}";;
    esac
  fi
}

# ---------- 依赖预检 ----------
cmd_check() {
  info "依赖预检（repo: $REPO_ROOT）"
  require_java
  require_maven
  require_node
  require_pnpm
  if have "$DOCKER_CMD"; then
    ok "docker: $("$DOCKER_CMD" --version 2>/dev/null)"
  elif have podman; then
    ok "podman: $(podman --version 2>/dev/null)"
  else
    warn "docker/podman 均未找到：单元测试（backend/frontend）不受影响；e2e 容器栈（e2e-up/e2e）需要其一。"
  fi
  ok "预检通过。一键用法：scripts/test-all.sh unit / integration / smoke / gate（兼容入口 backend / frontend / all；详见 scripts/test-all.sh help）"
}

# ---------- 准备（与 orca worktree hook 统一入口，不重复装依赖） ----------
ORCA_SETUP_SCRIPT="$SCRIPT_DIR/orca/setup-worktree.sh"
webapp_deps_ready() { # hook 已装好（或既有）依赖：workspace 根与 chat-sdk 的 node_modules 都在
  [ -d "$WEBAPP_DIR/node_modules" ] && [ -d "$WEBAPP_DIR/packages/chat-sdk/node_modules" ]
}
webapp_install() {
  [ -f "$WEBAPP_DIR/package.json" ] || die "找不到 $WEBAPP_DIR/package.json，webapp 目录不完整？"
  info "安装 webapp 依赖（pnpm install $TEST_ALL_PNPM_INSTALL_ARGS，固定 pnpm 版本）..."
  (cd "$WEBAPP_DIR" && pnpm_run install $TEST_ALL_PNPM_INSTALL_ARGS) \
    || die "webapp 依赖安装失败（可尝试 TEST_ALL_PNPM_INSTALL_ARGS='' 重跑，或检查网络）。"
  ok "webapp 依赖就绪"
}

cmd_prepare() {
  # 唯一环境/依赖准备入口是 orca worktree hook（scripts/orca/setup-worktree.sh：env 补缺+端口派生、
  # webapp pnpm 安装、scripts/e2e 依赖、后端工具链检查）；这里直接委托，避免两套安装逻辑/重复装依赖。
  if [ -f "$ORCA_SETUP_SCRIPT" ]; then
    info "委托 orca worktree hook 准备环境：scripts/orca/setup-worktree.sh（env 补缺/端口派生 + 依赖安装 + 后端检查）..."
    local rc=0
    bash "$ORCA_SETUP_SCRIPT" "$@" || rc=$?
    if [ "$rc" -eq 0 ]; then
      ok "准备完成（orca hook）。一键测试：scripts/test-all.sh unit | integration | smoke | gate；e2e 见 help（验收助手执行）"
    else
      warn "orca hook 返回非零（$rc）；按上方 [orca-setup] FAIL 行处理后重跑：bash scripts/orca/setup-worktree.sh"
    fi
    return "$rc"
  fi
  warn "未找到 scripts/orca/setup-worktree.sh（orca hook 缺失）→ 回退为内置准备：预检 + 安装 webapp 依赖"
  cmd_check
  webapp_install
  info "准备完成（内置回退）。一键测试：scripts/test-all.sh unit | integration | smoke | gate"
}

# ---------- 后端 ----------
cmd_backend() {
  local modules="" exact=0
  while [ $# -gt 0 ]; do
    case "$1" in
      --modules) modules="${2:-}"; shift 2;;
      --exact) exact=1; shift;;
      --) shift; break;;
      *) die "backend: 未知参数 $1（用 -- 之后的参数透传给 mvn）";;
    esac
  done
  require_java
  require_maven

  local pl_args=""
  if [ -n "$modules" ]; then
    local known="common auth chat headless launchers" m bad=""
    local IFS=','
    for m in $modules; do
      m="$(printf '%s' "$m" | tr -d ' ')"
      [ -z "$m" ] && continue
      case " $known " in
        *" $m "*) ;;
        *) bad="$bad $m";;
      esac
    done
    unset IFS
    [ -z "$bad" ] || die "backend: 未知模块:$bad（根 pom 的 <module> 只有:$known）"
    pl_args="-pl $modules"
    [ "$exact" -eq 1 ] || pl_args="$pl_args -am"
    info "mvn test（模块限定:$modules，$([ "$exact" -eq 1 ] && echo '不含上游' || echo '含上游依赖 -am')）"
  else
    info "mvn test（全模块）"
  fi

  # shellcheck disable=SC2086
  (cd "$REPO_ROOT" && "$MVN_CMD" -B test $pl_args \
      -Dspotless.skip="$SPOTLESS_SKIP" $TEST_ALL_MVN_ARGS "$@") \
    || { mvn_rc=$?; warn "后端单元测试失败（mvn test 退出码 $mvn_rc）。"; return "$mvn_rc"; }
  ok "后端单元测试通过"
}

# ---------- 前端 ----------
cmd_frontend() {
  local pkg="all" do_install=auto do_jest=1 do_tsc=1 do_build=1
  while [ $# -gt 0 ]; do
    case "$1" in
      --package) pkg="${2:-}"; shift 2;;
      --install) do_install=1; shift;;
      --skip-install) do_install=0; shift;;
      --skip-jest) do_jest=0; shift;;
      --skip-tsc) do_tsc=0; shift;;
      --skip-build) do_build=0; shift;;
      *) die "frontend: 未知参数 $1";;
    esac
  done
  case "$pkg" in
    all|supersonic-chat-sdk|supersonic-fe) ;;
    *) die "frontend: --package 只支持 supersonic-chat-sdk | supersonic-fe | all（注意包名是 supersonic-chat-sdk，目录叫 chat-sdk）";;
  esac
  require_node
  require_pnpm
  apply_node_legacy_provider
  local kr_before="$KNOWN_RED_HITS"

  local run_sdk=0 run_fe=0
  case "$pkg" in
    all) run_sdk=1; run_fe=1;;
    supersonic-chat-sdk) run_sdk=1;;
    supersonic-fe) run_fe=1;;
  esac

  if [ "$do_install" = "auto" ]; then
    if webapp_deps_ready; then
      info "webapp 依赖已就绪（orca hook / 既有 node_modules）→ 跳过重复安装（需重装加 --install）。"
      do_install=0
    else
      do_install=1
    fi
  fi
  if [ "$do_install" -eq 1 ]; then webapp_install; fi

  local failed=0
  if [ "$run_sdk" -eq 1 ]; then
    if [ "$do_jest" -eq 1 ]; then
      info "chat-sdk jest（CI 模式单次运行）..."
      (cd "$WEBAPP_DIR" && CI=1 pnpm_run --filter supersonic-chat-sdk test) || { warn "chat-sdk jest 失败"; failed=1; }
    fi
    if [ "$do_tsc" -eq 1 ]; then
      info "chat-sdk tsc 类型检查（tsconfig.json 已含 noEmit）..."
      (cd "$WEBAPP_DIR" && pnpm_run --filter supersonic-chat-sdk exec tsc -p tsconfig.json) || { warn "chat-sdk tsc 失败"; failed=1; }
    fi
  fi

  if [ "$run_fe" -eq 1 ]; then
    if [ "$do_jest" -eq 1 ]; then
      # supersonic-fe 的 jest 是脚手架遗留：jest.config.js 引用的 tests/PuppeteerEnvironment 在仓库里
      # 并不存在（历史从未入库）。存在才跑，缺席时明确跳过而不是静默失败。
      if [ -f "$WEBAPP_DIR/packages/supersonic-fe/tests/PuppeteerEnvironment" ]; then
        info "supersonic-fe jest（CI 模式单次运行）..."
        (cd "$WEBAPP_DIR" && CI=1 pnpm_run --filter supersonic-fe test) || { warn "supersonic-fe jest 失败"; failed=1; }
      else
        warn "supersonic-fe jest 跳过：脚手架遗留配置引用的 tests/PuppeteerEnvironment 不存在（该包当前无可用 jest 用例，单测在 supersonic-chat-sdk）。"
      fi
    fi
    if [ "$do_tsc" -eq 1 ]; then
      info "supersonic-fe tsc 类型检查（max setup + typescript5 --noEmit）..."
      local fe_tsc_log fe_tsc_rc errs
      fe_tsc_log="$(mktemp "${TMPDIR:-/tmp}/test-all-fe-tsc.XXXXXX")"
      (cd "$WEBAPP_DIR" && pnpm_run --filter supersonic-fe tsc) > "$fe_tsc_log" 2>&1
      fe_tsc_rc=$?
      if [ "$fe_tsc_rc" -eq 0 ]; then
        ok "supersonic-fe tsc 通过（存量既有红已清零，可从 TEST_ALL_KNOWN_RED 移除 fe-tsc）"
      else
        errs=$(grep -c "error TS" "$fe_tsc_log" 2>/dev/null || true); errs=${errs:-0}
        if known_red_stage fe-tsc; then
          tail -n 3 "$fe_tsc_log" | sed 's/^/    /'
          mark_known_red "supersonic-fe tsc 存量遗留类型错误 ${errs} 个（从未纳入任何门禁）"
        else
          tail -n 20 "$fe_tsc_log"
          warn "supersonic-fe tsc 失败（error TS × ${errs}）"; failed=1
        fi
      fi
      rm -f "$fe_tsc_log"
    fi
  fi

  if [ "$do_build" -eq 1 ]; then
    info "前端构建（chat-sdk build → supersonic-fe build:os-local → verify-bundle，与 build-webapp.mjs 同链路）..."
    if [ "$run_sdk" -eq 1 ]; then
      (cd "$WEBAPP_DIR" && pnpm_run --filter supersonic-chat-sdk build) || { warn "chat-sdk build 失败"; failed=1; }
    fi
    # build 与 jest/tsc 解耦：tsc 红不阻断 build 实测（各阶段独立报告）
    if [ "$run_fe" -eq 1 ]; then
      if (cd "$WEBAPP_DIR" && pnpm_run --filter supersonic-fe build:os-local); then
        (cd "$WEBAPP_DIR" && "$NODE_CMD" scripts/verify-bundle.mjs) || { warn "verify-bundle 失败"; failed=1; }
      else
        warn "supersonic-fe build 失败"; failed=1
      fi
    fi
  fi

  if [ "$failed" -ne 0 ]; then
    warn "前端测试有失败项，见上方逐层 [warn]。"
    return 1
  fi
  if [ "$KNOWN_RED_HITS" != "$kr_before" ]; then
    ok "前端测试通过（含 known-baseline 豁免，见上方 [known-baseline] 行；jest/tsc/build 覆盖见 README「一键测试」）"
  else
    ok "前端测试通过（jest/tsc/build 覆盖见 README「一键测试」）"
  fi
}

# ---------- e2e 容器栈（独立端口/独立库；宿主机 9080 不受影响） ----------
resolve_compose() { # 输出 compose 命令串；失败 die
  if [ -n "$E2E_COMPOSE" ]; then
    printf '%s' "$E2E_COMPOSE"; return 0
  fi
  if have "$DOCKER_CMD" && "$DOCKER_CMD" compose version >/dev/null 2>&1; then
    printf '%s compose' "$DOCKER_CMD"; return 0
  fi
  if have podman; then
    if podman compose version >/dev/null 2>&1; then printf 'podman compose'; return 0; fi
    if have podman-compose; then printf 'podman-compose'; return 0; fi
    die "检测到 podman，但既无 `podman compose` 也无 podman-compose，无法编排容器栈。请安装 podman-compose 或用 E2E_COMPOSE 指定。" 2
  fi
  die "缺少容器引擎：e2e 容器栈需要 docker（含 compose 插件）或 podman。单元测试不受影响；安装后重试，或用 E2E_COMPOSE 指定编排命令。" 2
}

compose() { # compose <args...>（自动 -p + --env-file）
  local engine; engine="$(resolve_compose)"
  # shellcheck disable=SC2086
  $engine -p "$E2E_PROJECT_NAME" --env-file "$E2E_STACK_ENV_FILE" -f "$E2E_DIR/docker-compose.e2e.yml" "$@"
}

resolve_release_dir() { # 输出 release 目录绝对路径；找不到 die（含明确指引）
  if [ -n "${SUPERSONIC_RELEASE_DIR:-}" ]; then
    local d; d="$SUPERSONIC_RELEASE_DIR"
    [ -f "$d/bin/supersonic-daemon.sh" ] \
      || die "SUPERSONIC_RELEASE_DIR=$d 里没有 bin/supersonic-daemon.sh，请指向解压后的 standalone release 目录（含 bin/ 与 webapp/）。" 2
    printf '%s' "$d"; return 0
  fi
  local newest="" d
  for d in "$REPO_ROOT"/assembly/build/supersonic-standalone-*/; do
    [ -f "${d}bin/supersonic-daemon.sh" ] || continue
    newest="${d%/}"
  done
  if [ -n "$newest" ]; then printf '%s' "$newest"; return 0; fi
  die "未找到可运行的 standalone release：请先执行 assembly/bin/supersonic-build.sh standalone（Windows 用 assembly\\bin\\supersonic-build.bat），
并把解压后的 supersonic-standalone-<版本> 目录用 SUPERSONIC_RELEASE_DIR=<绝对路径> 指给 e2e-up；或将其放入 assembly/build/ 供自动探测。" 2
}

gen_random_hex() { # gen_random_hex <bytes>
  local bytes="$1"
  if command -v openssl >/dev/null 2>&1; then openssl rand -hex "$bytes" 2>/dev/null && return 0; fi
  if have "$NODE_CMD"; then "$NODE_CMD" -p "require('crypto').randomBytes($bytes).toString('hex')" && return 0; fi
  return 1
}

ensure_stack_env_file() { # 生成 compose 所需密钥类环境（幂等，不覆盖已有值）
  mkdir -p "$(dirname "$E2E_STACK_ENV_FILE")"
  if [ ! -f "$E2E_STACK_ENV_FILE" ]; then
    local jwt dbpw
    jwt="$(gen_random_hex 64)" || die "无法生成 JWT secret（需要 openssl 或 node 任一可用）。"
    dbpw="$(gen_random_hex 16)" || die "无法生成 DB 密码（需要 openssl 或 node 任一可用）。"
    {
      echo "# e2e 容器栈环境（test-all.sh 自动生成；已 gitignore，不入库）。端口/库等可用环境变量覆盖后重跑 e2e-up。"
      echo "SUPERSONIC_JWT_SECRET=$jwt"
      echo "E2E_DB_PASSWORD=$dbpw"
      echo "E2E_WEB_PORT=$E2E_WEB_PORT"
      echo "E2E_PG_PORT=$E2E_PG_PORT"
    } > "$E2E_STACK_ENV_FILE"
    info "已生成栈环境文件 $E2E_STACK_ENV_FILE（JWT secret / DB 密码随机）"
  fi
}

probe_web() { # 探测宿主端口 web 可达（任意 HTTP 响应即视为就绪，与 fixtures/podman/up.py 口径一致）
  if have curl; then
    curl -s -o /dev/null --max-time 5 "http://localhost:$E2E_WEB_PORT/" && return 0
    return 1
  fi
  if have "$NODE_CMD"; then
    "$NODE_CMD" -e "fetch('http://localhost:$E2E_WEB_PORT/').then(()=>process.exit(0)).catch(()=>process.exit(1))" && return 0
    return 1
  fi
  warn "缺少 curl 和 node，无法探测就绪状态（栈仍在后台启动）。"; return 0
}

e2e_precheck() {
  # 9080 硬守卫已在端口解析阶段生效（resolve_e2e_web_port / resolve_e2e_pg_port 会把显式或 env 文件里的
  # 9080 warn 并回退到 19080 / 25432），到这里 E2E_WEB_PORT / E2E_PG_PORT 已不可能是 9080。
  resolve_compose >/dev/null
  require_node
  ok "容器编排: $(resolve_compose)；栈端口 web=$E2E_WEB_PORT pg=$E2E_PG_PORT（独立于 9080 主栈）"
}

cmd_e2e_prepare() {
  e2e_precheck
  if [ ! -f "$E2E_DIR/package.json" ]; then die "找不到 $E2E_DIR/package.json，scripts/e2e 不完整？"; fi
  info "安装 scripts/e2e 依赖（npm install）..."
  (cd "$E2E_DIR" && "$NPM_CMD" install) || die "scripts/e2e 依赖安装失败。"
  ok "scripts/e2e 依赖就绪"
  if [ ! -f "$E2E_ENV_FILE" ]; then
    if [ -f "$REPO_ROOT/.env.e2e.example" ]; then
      mkdir -p "$(dirname "$E2E_ENV_FILE")"
      sed "s|^E2E_BASE_URL=.*|E2E_BASE_URL=http://localhost:$E2E_WEB_PORT|" \
        "$REPO_ROOT/.env.e2e.example" > "$E2E_ENV_FILE"
      warn "已从模板引导 $E2E_ENV_FILE（E2E_BASE_URL 指向容器栈端口 $E2E_WEB_PORT）。请核对其中账号/LLM 网关等字段后使用。"
    else
      warn "缺少 .env.e2e.example，无法自动引导 e2e 配置，请手工准备 $E2E_ENV_FILE。"
    fi
  else
    ok "$E2E_ENV_FILE 已存在（不覆盖；默认 $REPO_ROOT/.env.e2e，可用 E2E_ENV_FILE 指定其它路径）"
  fi
  if [ "${E2E_SKIP_BROWSER_INSTALL:-0}" = "1" ]; then
    warn "按 E2E_SKIP_BROWSER_INSTALL=1 跳过 playwright chromium 安装。"
  else
    info "安装 playwright chromium（幂等，已装则秒过）..."
    (cd "$E2E_DIR" && npx playwright install chromium) || die "playwright chromium 安装失败（可用 E2E_SKIP_BROWSER_INSTALL=1 跳过）。"
    ok "playwright chromium 就绪"
  fi
  if ! have python3; then
    warn "未找到 python3：fixtures 重建（scripts/e2e/setup-env.sh）需要它；仅跑用例不受影响。"
  fi
}

cmd_e2e_up() {
  e2e_precheck
  local release; release="$(resolve_release_dir)"
  ensure_stack_env_file
  # 把探测到的 release 目录写进栈环境文件，compose 插值直接可用（进程环境仍优先）
  if grep -q '^SUPERSONIC_RELEASE_DIR=' "$E2E_STACK_ENV_FILE" 2>/dev/null; then
    sed -i.bak "s|^SUPERSONIC_RELEASE_DIR=.*|SUPERSONIC_RELEASE_DIR=$release|" "$E2E_STACK_ENV_FILE" && rm -f "$E2E_STACK_ENV_FILE.bak"
  else
    printf 'SUPERSONIC_RELEASE_DIR=%s\n' "$release" >> "$E2E_STACK_ENV_FILE"
  fi
  info "起容器栈（project=$E2E_PROJECT_NAME, web=http://localhost:$E2E_WEB_PORT, pg=localhost:$E2E_PG_PORT, release=$release）..."
  compose up -d || die "容器栈启动失败（compose up 非零）。"
  info "等待实例就绪（最长 ${E2E_UP_TIMEOUT}s；独立端口 $E2E_WEB_PORT，宿主机 9080 不受影响）..."
  local waited=0
  while [ "$waited" -lt "$E2E_UP_TIMEOUT" ]; do
    if probe_web; then ok "实例已就绪：http://localhost:$E2E_WEB_PORT（等待 ${waited}s）"; return 0; fi
    sleep 5; waited=$((waited + 5))
  done
  compose ps || true
  die "等待超时（${E2E_UP_TIMEOUT}s）：容器栈未就绪。用 scripts/test-all.sh e2e-status 查看状态与容器日志排查。"
}

cmd_e2e_down() {
  local purge=0
  [ "${1:-}" = "--purge" ] && purge=1
  e2e_precheck
  [ -f "$E2E_STACK_ENV_FILE" ] || warn "栈环境文件不存在（可能从未起过栈），仍尝试 down。"
  if [ "$purge" -eq 1 ]; then
    info "停容器栈并删除数据卷（--purge）..."
    compose down -v || die "compose down -v 失败。"
  else
    info "停容器栈（保留数据卷，重跑 e2e-up 可复用；彻底清理用 e2e-down --purge）..."
    compose down || die "compose down 失败。"
  fi
  ok "容器栈已停止"
}

cmd_e2e_status() {
  e2e_precheck
  info "容器栈状态（project=$E2E_PROJECT_NAME）..."
  compose ps || true
  if probe_web; then ok "web 可达: http://localhost:$E2E_WEB_PORT"; else warn "web 不可达: http://localhost:$E2E_WEB_PORT"; fi
  info "栈环境文件: $E2E_STACK_ENV_FILE；compose 文件: scripts/e2e/docker-compose.e2e.yml"
}

# 验收助手入口：准备 + 起栈 + 跑用例。
# owner 铁律：编码 worker 禁止执行本子命令（用例只写不跑）；e2e 执行与验收由独立验收助手完成。
cmd_e2e_run() {
  cmd_e2e_prepare
  cmd_e2e_up
  info "运行 e2e 用例（playwright）..."
  (cd "$E2E_DIR" && "$NPM_CMD" run test:e2e -- "$@") || die "e2e 用例失败（退出码 $?）。报告: scripts/e2e/playwright-report/" $?
  ok "e2e 完成（HTML 报告: scripts/e2e/playwright-report/，npm run test:e2e:report 查看）"
}

# ---------- 角色分层（SOUL §4 门禁表：unit/integration/smoke/gate） ----------
# 集成层名单：默认自动发现集成模块（launchers/standalone）下全部 @SpringBootTest 测试类（TEST_ALL_INTEGRATION_CLASSES
# 可覆盖；名单随代码演进自动更新，不写死）；单测层用否定名单排除它们，集成层用肯定名单单独跑（upstream 仅编译不重复跑单测）。
INTEGRATION_MAVEN_MODULE="${TEST_ALL_INTEGRATION_MODULE:-launchers/standalone}"
# 既有红阶段（既有基线、本工作流不修产品代码）：显式标注并计数、不计入退出码；TEST_ALL_STRICT=1 关闭豁免
KNOWN_RED_STAGES="${TEST_ALL_KNOWN_RED:-fe-tsc integration}"
TEST_ALL_STRICT="${TEST_ALL_STRICT:-0}"
KNOWN_RED_HITS=""
known_red_stage() { # known_red_stage <stage> → 0=按既有红处理（不判失败）
  [ "$TEST_ALL_STRICT" = "1" ] && return 1
  case " $KNOWN_RED_STAGES " in *" $1 "*) return 0 ;; esac
  return 1
}
mark_known_red() { # mark_known_red <描述>：显式列为既有红（计入 KNOWN_RED_HITS，不计入退出码）
  KNOWN_RED_HITS="${KNOWN_RED_HITS:+$KNOWN_RED_HITS; }$1"
  warn "[known-baseline] 既有红（不计入退出码）：$1；TEST_ALL_STRICT=1 可提升为失败。"
}
mvn_test_totals() { # mvn_test_totals <logfile> → 汇总各模块聚合行：「Tests run: N, Failures: F, Errors: E, Skipped: S」
  [ -f "$1" ] || return 0
  LC_ALL=C grep -E "Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+" "$1" 2>/dev/null \
    | grep -v -- "-- in " \
    | awk -F'[:,]' '{r+=$2; f+=$4; e+=$6; s+=$8; n++} END { if (n>0) printf "Tests run: %d, Failures: %d, Errors: %d, Skipped: %d", r, f, e, s }'
}
integration_classes() { # integration_classes [mvn 模块路径] → 回显该模块下 @SpringBootTest 测试类名单（空格分隔）
  if [ -n "${TEST_ALL_INTEGRATION_CLASSES:-}" ]; then
    printf '%s' "$TEST_ALL_INTEGRATION_CLASSES"; return 0
  fi
  local mod="${1:-$INTEGRATION_MAVEN_MODULE}" f cls classes=""
  while IFS= read -r f; do
    [ -n "$f" ] || continue
    case "$f" in *Test.java) ;; *) continue ;; esac
    cls="$(basename "$f" .java)"
    classes="${classes:+$classes }$cls"
  done < <(LC_ALL=C grep -rl "@SpringBootTest" "$REPO_ROOT/$mod/src/test" 2>/dev/null | LC_ALL=C sort)
  printf '%s' "$classes"
}
UNIT_TARGET="${TEST_ALL_UNIT_TARGET:-180}";            UNIT_LIMIT="${TEST_ALL_UNIT_LIMIT:-300}"
INTEGRATION_TARGET="${TEST_ALL_INTEGRATION_TARGET:-300}"; INTEGRATION_LIMIT="${TEST_ALL_INTEGRATION_LIMIT:-600}"
SMOKE_TARGET="${TEST_ALL_SMOKE_TARGET:-180}";          SMOKE_LIMIT="${TEST_ALL_SMOKE_LIMIT:-300}"
GATE_TARGET="${TEST_ALL_GATE_TARGET:-600}";            GATE_LIMIT="${TEST_ALL_GATE_LIMIT:-900}"

LAYER_T0=0
layer_start() { LAYER_T0=$(date +%s); }
layer_verdict() { # layer_verdict <name> <target_s> <limit_s>；超 limit 返回 1（判 FAIL）
  local el=$(( $(date +%s) - LAYER_T0 ))
  if [ "$el" -le "$3" ]; then
    if [ "$el" -gt "$2" ]; then
      printf "${C_INFO}[gate]${C_END} %s: 实测 %ds | 目标 %ds / 上限 %ds → 达限超目标（仍计入，建议优化）\n" "$1" "$el" "$2" "$3"
    else
      printf "${C_OK}[gate]${C_END} %s: 实测 %ds | 目标 %ds / 上限 %ds → 达标\n" "$1" "$el" "$2" "$3"
    fi
    return 0
  fi
  printf "${C_ERR}[gate]${C_END} %s: 实测 %ds | 目标 %ds / 上限 %ds → FAIL（超上限=不通过）\n" "$1" "$el" "$2" "$3"
  return 1
}
integration_class_flags() { # 单测层排除形式: -Dtest=!A,!B,...
  local out="" c
  for c in $(integration_classes); do out="${out}!${c},"; done
  printf -- "-Dtest=%s" "${out%,}"
}
integration_class_pos() { # integration_class_pos <classes...> → 肯定形式: -Dtest=A,B,...
  local out="" c
  for c in $1; do out="${out}${c},"; done
  printf -- "-Dtest=%s" "${out%,}"
}
run_mvn_logged() { # run_mvn_logged <logfile> <mvn args...>：边流式输出边存日志（供解析测试计数）
  local logf="$1"; shift
  (cd "$REPO_ROOT" && "$MVN_CMD" -B "$@") 2>&1 | tee "$logf"
  return "${PIPESTATUS[0]}"
}

cmd_unit() {
  layer_start; local rc=0 ex classes logf mvn_rc=0 totals
  require_java; require_maven
  classes="$(integration_classes)"
  ex=$(integration_class_flags)
  logf="$(mktemp "${TMPDIR:-/tmp}/test-all-unit.XXXXXX")"
  info "[unit] 后端单测层（全 reactor mvn test，排除 $(printf '%s' "$classes" | wc -w | tr -d ' ') 个 @SpringBootTest 集成类）..."
  # shellcheck disable=SC2086
  run_mvn_logged "$logf" test "$ex" -Dsurefire.failIfNoSpecifiedTests=false \
      -Dspotless.skip="$SPOTLESS_SKIP" $TEST_ALL_MVN_ARGS || mvn_rc=$?
  totals="$(mvn_test_totals "$logf")"; rm -f "$logf"
  if [ "$mvn_rc" -ne 0 ]; then
    warn "[unit] 后端单测失败（退出码 $mvn_rc；${totals:-无聚合行}）"; rc=1
  else
    ok "[unit] 后端单测通过（${totals:-无聚合行}）"
  fi
  info "[unit] 前端单测层（chat-sdk jest + 两包 tsc，不含 build）..."
  cmd_frontend --skip-build || rc=1
  layer_verdict unit "$UNIT_TARGET" "$UNIT_LIMIT" || rc=1
  return "$rc"
}

cmd_integration() {
  local modules="$INTEGRATION_MAVEN_MODULE"
  while [ $# -gt 0 ]; do
    case "$1" in
      --modules) modules="${2:-}"; shift 2;;
      *) die "integration: 未知参数 $1（仅支持 --modules <mvn -pl 模块路径>）";;
    esac
  done
  case "$modules" in launchers|standalone) modules="launchers/standalone";; esac
  require_java; require_maven
  layer_start; local rc=0 pos classes logf mvn_rc=0 totals
  classes="$(integration_classes "$modules")"
  [ -n "$classes" ] || die "integration: 未发现 @SpringBootTest 测试类（模块 $modules）——检查模块路径或用 TEST_ALL_INTEGRATION_CLASSES 指定。"
  pos=$(integration_class_pos "$classes")
  logf="$(mktemp "${TMPDIR:-/tmp}/test-all-integration.XXXXXX")"
  info "[integration] 集成层（$modules 的 @SpringBootTest 段，$(printf '%s' "$classes" | wc -w | tr -d ' ') 个：$classes）..."
  # shellcheck disable=SC2086
  run_mvn_logged "$logf" test -pl "$modules" -am "$pos" \
      -Dsurefire.failIfNoSpecifiedTests=false -Dspotless.skip="$SPOTLESS_SKIP" $TEST_ALL_MVN_ARGS || mvn_rc=$?
  totals="$(mvn_test_totals "$logf")"; rm -f "$logf"
  if [ "$mvn_rc" -ne 0 ]; then
    if known_red_stage integration; then
      mark_known_red "integration 层 @SpringBootTest 既有红（${totals:-mvn 退出码 $mvn_rc}）"
    else
      warn "[integration] 集成测试失败（退出码 $mvn_rc；${totals:-无聚合行}）。"; rc=1
    fi
  else
    ok "[integration] 集成层通过（${totals:-无聚合行}）"
  fi
  layer_verdict integration "$INTEGRATION_TARGET" "$INTEGRATION_LIMIT" || rc=1
  return "$rc"
}

cmd_smoke() {
  layer_start; local rc=0 logf mvn_rc=0 totals
  require_java; require_maven
  logf="$(mktemp "${TMPDIR:-/tmp}/test-all-smoke.XXXXXX")"
  info "[smoke] 后端核心主链路（SQL 解析/方言改写核心模块 common,auth,headless/core 全部单测）..."
  # shellcheck disable=SC2086
  run_mvn_logged "$logf" test -pl common,auth,headless/core -am \
      -Dspotless.skip="$SPOTLESS_SKIP" $TEST_ALL_MVN_ARGS || mvn_rc=$?
  totals="$(mvn_test_totals "$logf")"; rm -f "$logf"
  if [ "$mvn_rc" -ne 0 ]; then warn "[smoke] 后端核心链冒烟失败（退出码 $mvn_rc；${totals:-无聚合行}）"; rc=1; else ok "[smoke] 后端核心链冒烟通过（${totals:-无聚合行}）"; fi
  info "[smoke] 前端核心主链路（chat-sdk jest，聊天渲染核心链）..."
  require_node; require_pnpm; apply_node_legacy_provider
  if ! webapp_deps_ready; then webapp_install || rc=1; fi
  (cd "$WEBAPP_DIR" && CI=1 pnpm_run --filter supersonic-chat-sdk test) \
    || { warn "[smoke] chat-sdk jest 失败"; rc=1; }
  layer_verdict smoke "$SMOKE_TARGET" "$SMOKE_LIMIT" || rc=1
  return "$rc"
}

cmd_gate() {
  local t0=$(date +%s) rc=0
  info "[gate] 提交前总门禁：unit → integration → smoke（聚合退出码；e2e 为验收助手车道，不含）..."
  cmd_unit        || rc=1
  cmd_integration || rc=1
  cmd_smoke       || rc=1
  local el=$(( $(date +%s) - t0 ))
  if [ "$el" -le "$GATE_LIMIT" ]; then
    if [ "$el" -gt "$GATE_TARGET" ]; then
      printf "${C_INFO}[gate]${C_END} 总门禁: 实测 %ds | 目标 %ds / 上限 %ds → 达限超目标\n" "$el" "$GATE_TARGET" "$GATE_LIMIT"
    else
      printf "${C_OK}[gate]${C_END} 总门禁: 实测 %ds | 目标 %ds / 上限 %ds → 达标\n" "$el" "$GATE_TARGET" "$GATE_LIMIT"
    fi
  else
    printf "${C_ERR}[gate]${C_END} 总门禁: 实测 %ds | 目标 %ds / 上限 %ds → FAIL（超上限=不通过）\n" "$el" "$GATE_TARGET" "$GATE_LIMIT"
    rc=1
  fi
  if [ "$rc" -eq 0 ]; then
    if [ -n "$KNOWN_RED_HITS" ]; then
      info "[gate] 总门禁通过（既有红已显式列出、未计入判定）：$KNOWN_RED_HITS"
    else
      info "[gate] 总门禁通过。"
    fi
  else
    warn "[gate] 总门禁未通过（见上方逐层 FAIL/红项）。"
  fi
  return "$rc"
}

cmd_all() {
  # 聚合各层结果而非首败即停：后端失败也继续跑前端，一次给出完整分层报告，退出码聚合
  local rc=0
  cmd_backend || rc=1
  cmd_frontend || rc=1
  if [ "$rc" -eq 0 ]; then
    info "all 完成（backend + frontend 全绿；e2e 按铁律不在 all 内，由验收助手经 `e2e` 子命令执行）。"
  else
    warn "all 有失败层，见上方逐层 [warn]；退出码 $rc。"
  fi
  return "$rc"
}

usage() { awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; }

cd "$REPO_ROOT" || die "无法进入仓库根目录 $REPO_ROOT"

case "${1:-help}" in
  check) shift; cmd_check "$@";;
  prepare) shift; cmd_prepare "$@";;
  unit) shift; cmd_unit "$@";;
  integration) shift; cmd_integration "$@";;
  smoke) shift; cmd_smoke "$@";;
  gate) shift; cmd_gate "$@";;
  backend) shift; cmd_backend "$@";;
  frontend) shift; cmd_frontend "$@";;
  all) shift; cmd_all "$@";;
  e2e-prepare) shift; cmd_e2e_prepare "$@";;
  e2e-up) shift; cmd_e2e_up "$@";;
  e2e-down) shift; cmd_e2e_down "$@";;
  e2e-status) shift; cmd_e2e_status "$@";;
  e2e) shift; cmd_e2e_run "$@";;
  help|-h|--help) usage;;
  *) die "未知命令: $1（可用命令见 scripts/test-all.sh help）";;
esac
