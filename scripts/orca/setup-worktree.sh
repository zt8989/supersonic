#!/usr/bin/env bash
# Orca worktree setup hook —— supersonic（由仓库根 orca.yaml 的 scripts.setup 调用）
#
# 运行环境（Orca 注入，机制详见 templates/orca-hooks/README.md 与仓库内 scripts/orca/README.md）：
#   cwd = 新 worktree 根；ORCA_ROOT_PATH=主检出；ORCA_WORKTREE_PATH=本 worktree；
#   ORCA_WORKSPACE_NAME / ORCA_WORKSPACE_ID = 工作区名/ID。
#
# 行为（幂等、各步计时、失败不静默；任一步 FAIL 则非 0 退出，但不会阻断 worktree 创建）：
#   1) env 补缺+派生：从主检出复制缺失的 gitignored env 文件（只补缺不覆盖），并把会与主 dev
#      冲突的端口/库名/项目名派生为 worktree 唯一值（绝不占用/改动 9080 主栈与其数据卷）；
#      在 worktree 根落 WORKTREE_ENV.md（派生规则 + 本 worktree 实际取值 + 清理命令）。
#   2) 前端依赖：node 18.20.7 + pnpm 9（local conf → nvm → 候选目录 → PATH）→ webapp
#      `pnpm install --offline --frozen-lockfile`，离线失败（缓存缺包）才联网重试并说明；
#      锁文件被安装改动时还原。
#   3) e2e 依赖：scripts/e2e 安装（package-lock.json 被 gitignore，先从主检出补拷再 npm ci；
#      无 lock 可拷时 npm install --prefer-offline；playwright 浏览器按 .env.e2e 的
#      E2E_CHROME_PATH 决定是否核对，缺则尽力安装 chromium）。
#   4) 后端就绪检查：mvn/java 可用即 PASS（依赖共享 ~/.m2，无需按 worktree 安装）。
#   5) 汇总：各步耗时与结果表 + 派生值清单 + 派生端口只读冲突核对（docker ps / 本机探测，尽力而为）。
#
# 跨平台边界：bash + 常规 POSIX 工具。macOS/Linux 原生（/bin/bash、zsh 均可调起）；Windows 走 Git Bash
# （orca.yaml 用 git 的 shell alias 调起，Git 自带 bash 必被解析，不依赖用户 PATH；见 orca.yaml 注释）。
# Windows 下：路径兼容 `C:/...` / `C:\...` / `/c/...`（脚本内部统一归一为 msys `/c/...` 写法）、
# 含空格路径全程加引号、npm/pnpm/corepack/mvn 的 Windows `.cmd` 后缀自动解析、chmod 等 POSIX-only 操作
# 失败只告警不中断。详见 scripts/orca/README.md「跨平台」段与 worktree-setup.conf 的 setup.local.conf 示例。

set -u

# ---------- 基础 ----------
log()  { printf '[orca-setup] %s\n' "$*"; }
warn() { printf '[orca-setup][WARN] %s\n' "$*"; }
die()  { printf '[orca-setup][FAIL] %s\n' "$*" >&2; }

# 平台：MSYS/MINGW（Git Bash 等）视为 Windows 口径
IS_WIN=0
case "$(uname -s 2>/dev/null || printf '')" in MINGW*|MSYS*|CYGWIN*) IS_WIN=1 ;; esac

# 路径归一：`\`→`/`；Windows 盘符路径 `C:/x` → msys `/c/x`（仅 msys 下，避免 bash 内 `[ = ]`、分支判断因写法不同误判）；
# 去尾斜杠与 Windows `//?/` 长路径前缀。macOS/Linux 下只做反斜杠与尾斜杠归一（无副作用）。
norm_path() {
  local p="$1"
  p=$(printf '%s' "$p" | tr '\\' '/')
  case "$p" in //?/*) p=${p#//?/} ;; esac
  if [ "$IS_WIN" = 1 ]; then
    case "$p" in
      [A-Za-z]:/*) p="/$(printf '%s' "${p%%:*}" | tr '[:upper:]' '[:lower:]')${p#?:}" ;;
    esac
  fi
  while [ "${#p}" -gt 1 ] && [ "${p%/}" != "$p" ]; do p=${p%/}; done
  printf '%s' "$p"
}

# 两路径是否同一处（Windows 上大小写不敏感 + 归一后再比）
same_path() {
  local a b
  a=$(norm_path "$1"); b=$(norm_path "$2")
  if [ "$IS_WIN" = 1 ]; then
    [ "$(printf '%s' "$a" | tr '[:upper:]' '[:lower:]')" = "$(printf '%s' "$b" | tr '[:upper:]' '[:lower:]')" ]
  else
    [ "$a" = "$b" ]
  fi
}

# 命令解析：先按原名，再按 Windows 的 .cmd/.exe/.bat 后缀找（Git Bash 下 `command -v pnpm` 不识 .cmd）
resolve_cmd() {
  local n="$1" c
  for c in "$n" "$n.cmd" "$n.exe" "$n.bat"; do
    if command -v "$c" >/dev/null 2>&1; then command -v "$c"; return 0; fi
  done
  return 1
}

# 目录里找 node 可执行文件（POSIX `node` / Windows `node.exe` / `bin/node`）
node_in_dir() {
  local d="$1" c
  [ -n "$d" ] || return 1
  for c in "$d/node" "$d/node.exe" "$d/bin/node"; do
    [ -f "$c" ] && { printf '%s' "$c"; return 0; }
  done
  return 1
}

# POSIX-only 操作（chmod/ln 等）：失败只告警，不中断（Windows 上语义受限或会被 git 忽略）
soft_posix() {
  local what="$1"; shift
  if "$@" >/dev/null 2>&1; then return 0; fi
  warn "POSIX-only 操作未生效（不阻断）：${what}"
  return 1
}

STEP_START=$(date +%s)
WT=$(norm_path "${ORCA_WORKTREE_PATH:-$PWD}")
MAIN_ROOT=$(norm_path "${ORCA_ROOT_PATH:-}")
CONF_REL="scripts/orca/worktree-setup.conf"
LOCAL_CONF_REL="scripts/orca/setup.local.conf"

declare -a STEP_ROWS=()
step_begin() { STEP_T0=$(date +%s); STEP_NAME="$1"; }
step_end() { # $1=PASS|WARN|FAIL|SKIP  $2=说明
  local t=$(( $(date +%s) - STEP_T0 ))
  STEP_ROWS+=("${STEP_NAME}|${1}|${t}s|${2}")
  case "$1" in
    PASS|SKIP) log "step[${STEP_NAME}] ${1} (${t}s): ${2}" ;;
    WARN)      warn "step[${STEP_NAME}] WARN (${t}s): ${2}" ;;
    *)         die  "step[${STEP_NAME}] FAIL (${t}s): ${2}" ;;
  esac
}
ANY_FAIL=0
mark_fail() { ANY_FAIL=1; }

# ---------- 参数加载（主检出 conf → worktree conf → 主检出 local → worktree local；同名键后 source 者覆盖前者）----------
# 注意：本文件与 conf 内是赋值语句，同名键会覆盖环境变量；只有这些文件未定义的键
# （如 ORCA_SETUP_NODE_BIN、NODE_HOME、JAVA_HOME）才是环境变量优先。
load_conf() {
  local f
  for f in "${MAIN_ROOT:+$MAIN_ROOT/$CONF_REL}" "$WT/$CONF_REL" \
           "${MAIN_ROOT:+$MAIN_ROOT/$LOCAL_CONF_REL}" "$WT/$LOCAL_CONF_REL"; do
    [ -n "$f" ] && [ -f "$f" ] && # shellcheck disable=SC1090
      { log "load conf: $f"; . "$f"; }
  done
}
load_conf
: "${ORCA_SETUP_ENV_FILES:=}"
: "${ORCA_SETUP_PORT_WEB:=22000-22999}"
: "${ORCA_SETUP_PORT_PG:=25000-25999}"
: "${ORCA_SETUP_PORT_MOCK_THINK:=21000-21999}"
: "${ORCA_SETUP_PORT_MOCK_S2SQL:=20000-20999}"
: "${ORCA_SETUP_PORT_EXCLUDE:=9080 15432 18001 18081}"
: "${ORCA_SETUP_WEBAPP_DIR:=webapp}"
: "${ORCA_SETUP_E2E_DIR:=scripts/e2e}"
: "${ORCA_SETUP_NODE_VERSION:=18.20.7}"
: "${ORCA_SETUP_PNPM_MAJOR:=9}"
: "${ORCA_SETUP_E2E_NODE_VERSION:=20}"
: "${ORCA_SETUP_LOCKFILES:=}"
_node_major="${ORCA_SETUP_NODE_VERSION%%.*}"
: "${ORCA_SETUP_NODE_CANDIDATE_DIRS:=$HOME/apps/node$_node_major $HOME/apps/nodejs$_node_major $HOME/apps/node}"
: "${ORCA_SETUP_JAVA_CANDIDATE_DIRS:=$HOME/apps/jdk-17 $HOME/apps/jdk17 $HOME/apps/java-17}"
if [ -z "${ORCA_SETUP_BROWSER_CANDIDATES+x}" ]; then
  # E2E_CHROME_PATH 未配时的本机浏览器提示候选（仅提示，不改 .env.e2e）；conf 可用同名数组覆盖
  ORCA_SETUP_BROWSER_CANDIDATES=(
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
    "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"
    "/usr/bin/google-chrome"
    "/usr/bin/chromium"
    "C:/Program Files/Google/Chrome/Application/chrome.exe"
    "C:/Program Files (x86)/Google/Chrome/Application/chrome.exe"
    "C:/Program Files/Microsoft/Edge/Application/msedge.exe"
    "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe"
  )
fi
nvm_dir="${NVM_DIR:-$HOME/.nvm}"
log "平台=$(uname -s 2>/dev/null || printf unknown)（IS_WIN=${IS_WIN}）；worktree=${WT}；主检出=${MAIN_ROOT:-未注入}"

# ---------- 派生原语 ----------
hash_hex8() { # stdin → 前 8 位十六进制
  local h=""
  if command -v sha256sum >/dev/null 2>&1; then h=$(sha256sum | cut -d' ' -f1)
  elif command -v shasum >/dev/null 2>&1; then h=$(shasum -a 256 | cut -d' ' -f1)
  else h=$(openssl dgst -sha256 2>/dev/null | awk '{print $NF}'); fi
  printf '%s' "${h:-00000000000000000000000000000000}" | cut -c1-8
}
make_slug() { # $1=原文 → 小写、非字母数字转 -、去首尾 -、≤20 字符
  printf '%s' "$1" | tr '[:upper:]' '[:lower:]' \
    | sed -E 's/[^a-z0-9]+/-/g; s/^-+//; s/-+$//' | cut -c1-20
}
port_excluded() {
  local p="$1" x
  for x in $ORCA_SETUP_PORT_EXCLUDE; do [ "$x" = "$p" ] && return 0; done
  return 1
}
port_busy() { # 本机回环探测：连得上=忙（bash /dev/tcp；Git Bash 的 bash 同样支持）
  (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null && return 0
  return 1
}
derive_port() { # $1=range $2=种子 → 回显端口；找不到空闲端口回显空
  local range="$1" seed="$2" start end span h n p tried
  start="${range%-*}"; end="${range#*-}"
  case "$start$end" in ''|*[!0-9]*) printf ''; return ;; esac
  span=$(( end - start + 1 )); [ "$span" -le 0 ] && { printf ''; return; }
  h=$(printf '%s' "$seed" | hash_hex8)
  n=$(( 16#$h ))
  p=$(( start + n % span )); tried=0
  while [ "$tried" -lt "$span" ]; do
    if ! port_excluded "$p" && ! port_busy "$p"; then printf '%s' "$p"; return; fi
    p=$(( p + 1 )); [ "$p" -gt "$end" ] && p=$start
    tried=$(( tried + 1 ))
  done
  printf ''
}
swap_url_port() { # $1=url $2=newport（有端口则换，无端口则补）
  local v="$1"
  case "$v" in
    *://*:[0-9]*)
      printf '%s' "$v" | sed -E "s|^(https?://[^/]+):[0-9]+|\1:$2|" ;;
    *://*)
      printf '%s' "$v" | sed -E "s|^(https?://[^/]+)\$|\1:$2|" ;;
    *) printf '%s' "$v" ;;
  esac
}
normalize_lf() { # $1=file → 若含 CR（CRLF 行尾）则归一为 LF（tr 二进制安全；MSYS 的 sed/grep 是文本模式，CR 会被吞）
  local n
  n=$(LC_ALL=C tr -cd '\r' < "$1" 2>/dev/null | wc -c | tr -d ' ')
  [ "${n:-0}" -gt 0 ] || return 1
  LC_ALL=C tr -d '\r' < "$1" > "$1.lf.tmp" && mv "$1.lf.tmp" "$1"
}
get_kv() { # $1=file $2=key → 回显值（去 CR 与首尾引号；不存在回显空）
  local v
  v=$(LC_ALL=C grep -E "^${2}=" "$1" 2>/dev/null | head -n1 | cut -d= -f2- | tr -d '\r')
  case "$v" in
    \"*\") v=${v#\"}; v=${v%\"} ;;
    \'*\') v=${v#\'}; v=${v%\'} ;;
  esac
  printf '%s' "$v"
}
sed_repl_escape() { # sed 替换串转义（\ & | 为 sed 元字符）
  printf '%s' "$1" | sed -e 's/[\\&|]/\\&/g'
}
set_kv() { # $1=file $2=key $3=value（同名键行全部改写，无则追加；get_kv 只读首行；调用前 env 文件已 normalize_lf）
  local f="$1" k="$2" v="$3" repl
  repl=$(sed_repl_escape "$v")
  if LC_ALL=C grep -qE "^${k}=" "$f" 2>/dev/null; then
    LC_ALL=C sed -i.bak "s|^${k}=.*|${k}=${repl}|" "$f" && rm -f "$f.bak"
  else
    if [ -s "$f" ] && [ -n "$(tail -c 1 "$f" 2>/dev/null)" ]; then printf '\n' >> "$f"; fi
    printf '%s=%s\n' "$k" "$v" >> "$f"
  fi
}
prepend_note() { # $1=file $2=note 文本（临时文件拼接，一次性）
  local f="$1" note="$2" tmp
  tmp=$(mktemp "${TMPDIR:-/tmp}/orca-setup.XXXXXX") || return 1
  { printf '%s\n' "$note"; cat "$f"; } > "$tmp" && mv "$tmp" "$f"
}

# ---------- 步骤 0：主检出定位 ----------
step_begin "main-root"
MAIN_IS_SELF=0
if [ -z "$MAIN_ROOT" ]; then
  MAIN_ROOT=$(norm_path "$(git -C "$WT" worktree list --porcelain 2>/dev/null | sed -n 's/^worktree //p' | head -n1)")
fi
if [ -n "$MAIN_ROOT" ] && [ -d "$MAIN_ROOT" ]; then
  if same_path "$MAIN_ROOT" "$WT"; then
    MAIN_IS_SELF=1
    step_end SKIP "ORCA_ROOT_PATH 即本目录（主检出自跑），env 补缺步骤将跳过"
  else
    if [ -n "${ORCA_ROOT_PATH:-}" ]; then src="ORCA_ROOT_PATH 注入"; else src="git worktree list 兜底"; fi
    step_end PASS "主检出=${MAIN_ROOT}（来源：${src}）"
  fi
else
  MAIN_ROOT=""
  step_end WARN "主检出不可用（ORCA_ROOT_PATH 未注入且 git worktree list 不可用）；env 补缺将跳过，仅装依赖"
fi

# ---------- 步骤 1：派生值 ----------
step_begin "derive"
SLUG_RAW=$(basename "$WT")
SLUG=$(make_slug "$SLUG_RAW"); [ -z "$SLUG" ] && SLUG="wt"
DB_SUFFIX=$(printf '%s' "$SLUG" | tr '-' '_')
SEED="$WT"
WEB_PORT=$(derive_port "$ORCA_SETUP_PORT_WEB" "$SEED-web")
PG_PORT=$(derive_port "$ORCA_SETUP_PORT_PG" "$SEED-pg")
THINK_PORT=$(derive_port "$ORCA_SETUP_PORT_MOCK_THINK" "$SEED-mock-think")
S2SQL_PORT=$(derive_port "$ORCA_SETUP_PORT_MOCK_S2SQL" "$SEED-mock-s2sql")
DERIVE_OK=1
if [ -z "$WEB_PORT" ] || [ -z "$PG_PORT" ] || [ -z "$THINK_PORT" ] || [ -z "$S2SQL_PORT" ]; then
  DERIVE_OK=0
fi
if [ "$DERIVE_OK" = 1 ]; then
  step_end PASS "slug=$SLUG web=$WEB_PORT pg=$PG_PORT mock_think=$THINK_PORT mock_s2sql=${S2SQL_PORT}（段 $ORCA_SETUP_PORT_WEB / $ORCA_SETUP_PORT_PG / $ORCA_SETUP_PORT_MOCK_THINK / ${ORCA_SETUP_PORT_MOCK_S2SQL}）"
else
  step_end FAIL "端口段耗尽或非法：web=$WEB_PORT pg=$PG_PORT think=$THINK_PORT s2sql=${S2SQL_PORT}；检查 setup conf 的段配置与本机占用"
  mark_fail
fi

# ---------- 步骤 2：env 补缺 + 派生改写 ----------
step_begin "env-copy"
ENV_ROWS=()
copy_env_file() { # $1=相对路径 $2=文件用途标识
  local rel="$1" kind="$2" src="$MAIN_ROOT/$rel" dst="$WT/$rel"
  if [ -f "$dst" ]; then ENV_ROWS+=("$rel|SKIP|worktree 已存在，只补缺不覆盖"); return; fi
  if [ ! -f "$src" ]; then ENV_ROWS+=("$rel|WARN|主检出没有该文件，跳过（需 owner 在主检出补）"); warn "主检出缺 ${rel}，未复制"; return; fi
  mkdir -p "$(dirname "$dst")"
  cp -p "$src" "$dst" || { ENV_ROWS+=("$rel|FAIL|复制失败"); mark_fail; return; }
  local note eol_note=""
  if normalize_lf "$dst"; then eol_note="；原 CRLF 行尾已归一为 LF"; log "env 行尾归一：$rel CRLF→LF（值语义不变）"; fi
  case "$kind" in
    deploy)
      set_kv "$dst" COMPOSE_PROJECT_NAME "supersonic-$SLUG"
      set_kv "$dst" WEB_HOST_PORT "$WEB_PORT"
      set_kv "$dst" PG_HOST_PORT "$PG_PORT"
      set_kv "$dst" POSTGRES_DB "supersonic_${DB_SUFFIX}"
      note="# [orca-setup] 本文件由 worktree setup hook 从主检出复制并派生改写（$(date '+%F %T')）：
# worktree=$WT slug=$SLUG web=$WEB_PORT pg=$PG_PORT db=supersonic_${DB_SUFFIX}
# 派生规则见 scripts/orca/worktree-setup.conf 与 WORKTREE_ENV.md。
# 本 worktree 起实例必须用 docker-compose-accept-template.yml（卷名按项目名自动隔离）；
# 严禁用它跑 docker-compose-deploy.yml（其卷 supersonic_pg_data/supersonic_app_logs 与
# 网络 supersonic-net 属 9080 主栈，绝不可占用或重启）。"
      ;;
    e2e)
      set_kv "$dst" E2E_BASE_URL "$(swap_url_port "$(get_kv "$dst" E2E_BASE_URL)" "$WEB_PORT")"
      set_kv "$dst" E2E_THINK_MOCK_BASE_URL "$(swap_url_port "$(get_kv "$dst" E2E_THINK_MOCK_BASE_URL)" "$THINK_PORT")"
      set_kv "$dst" E2E_S2SQL_MOCK_BASE_URL "$(swap_url_port "$(get_kv "$dst" E2E_S2SQL_MOCK_BASE_URL)" "$S2SQL_PORT")"
      note="# [orca-setup] 本文件由 worktree setup hook 从主检出复制并派生改写（$(date '+%F %T')）：
# worktree=$WT slug=$SLUG
# E2E_BASE_URL→:$WEB_PORT  THINK mock→:$THINK_PORT  S2SQL mock→:${S2SQL_PORT}（原凭据与机器值原样保留）
# 派生规则见 scripts/orca/worktree-setup.conf 与 WORKTREE_ENV.md。"
      ;;
    *)
      note="# [orca-setup] 由 worktree setup hook 从主检出补缺复制（$(date '+%F %T')），未派生改写。"
      ;;
  esac
  prepend_note "$dst" "$note" || warn "$rel 派生头注释写入失败（改写本身已完成）"
  ENV_ROWS+=("$rel|PASS|已复制并派生改写（${kind}${eol_note}）")
}
if [ "$MAIN_IS_SELF" = 1 ]; then
  step_end SKIP "主检出自跑，无需补缺"
elif [ -z "$MAIN_ROOT" ]; then
  step_end WARN "无主检出可用，env 补缺跳过（依赖照装；env 需手工准备）"
else
  bad=0
  for rel in $ORCA_SETUP_ENV_FILES; do
    [ -n "$rel" ] || continue
    kind=other
    case "$rel" in docker/deploy/.env) kind=deploy ;; .env.e2e) kind=e2e ;; esac
    copy_env_file "$rel" "$kind"
  done
  for r in "${ENV_ROWS[@]}"; do case "$r" in *"|FAIL|"*) bad=1 ;; esac; done
  if [ "$bad" = 1 ]; then
    step_end FAIL "$(printf '%s; ' "${ENV_ROWS[@]}")"; mark_fail
  else
    step_end PASS "$(printf '%s; ' "${ENV_ROWS[@]}")"
  fi
fi

# ---------- 步骤 2b：POSIX-only 权限位（尽力而为，不中断） ----------
step_begin "posix-perms"
if [ "$IS_WIN" = 1 ]; then
  step_end SKIP "Windows（Git Bash）：可执行位不影响调用，跳过 chmod（避免改动工作区文件模式）"
elif [ -f "$WT/scripts/orca/setup-worktree.sh" ] && [ ! -x "$WT/scripts/orca/setup-worktree.sh" ]; then
  soft_posix "chmod +x scripts/orca/setup-worktree.sh" chmod +x "$WT/scripts/orca/setup-worktree.sh" \
    && step_end PASS "已补 setup-worktree.sh 可执行位" \
    || step_end WARN "setup-worktree.sh 可执行位未补上（不影响 bash 显式调用）"
else
  step_end SKIP "无可执行位需补（或文件不存在）"
fi

# ---------- WORKTREE_ENV.md 说明 ----------
write_note_md() {
  local f="$WT/WORKTREE_ENV.md"
  if [ -f "$f" ]; then log "WORKTREE_ENV.md 已存在，跳过（只补缺）"; return; fi
  cat > "$f" <<EOF
# WORKTREE_ENV —— 本 worktree 的派生环境说明（setup hook 生成）

## 为什么不是原样拷贝
主检出里的 env 是主 dev（9080 栈 / PG 15432 / 数据卷 supersonic_pg*）的配置。本 worktree
把会冲突的端口、库名、compose 项目名**按 worktree 派生成唯一值**，e2e/验收实例与主栈互不干扰。
绝不用本 worktree 跑 docker-compose-deploy.yml（其卷 supersonic_pg_data / supersonic_app_logs
与网络 supersonic-net 属 9080 主栈）；起实例一律用 docker/deploy/docker-compose-accept-template.yml。

## 派生规则（确定性：同一路径结果恒定；被占/命中排除表则段内 +1 探测）
- slug = ORCA_WORKTREE_PATH basename 归一（小写、非字母数字→"-"、≤20）：\`$SLUG\`
- 种子 = worktree 绝对路径（归一为 POSIX 写法）：\`$WT\`；端口段见 scripts/orca/worktree-setup.conf，排除表：$ORCA_SETUP_PORT_EXCLUDE

## 本 worktree 实际取值
| 项 | 值 | 来源文件 |
|---|---|---|
| WEB_HOST_PORT / E2E_BASE_URL 端口 | $WEB_PORT | docker/deploy/.env、.env.e2e |
| PG_HOST_PORT | $PG_PORT | docker/deploy/.env |
| COMPOSE_PROJECT_NAME | supersonic-$SLUG | docker/deploy/.env |
| POSTGRES_DB | supersonic_${DB_SUFFIX} | docker/deploy/.env |
| E2E_THINK_MOCK_BASE_URL 端口 | $THINK_PORT | .env.e2e |
| E2E_S2SQL_MOCK_BASE_URL 端口 | $S2SQL_PORT | .env.e2e |

## env 文件补缺结果
$(for r in "${ENV_ROWS[@]:-}"; do [ -n "$r" ] && printf -- '- %s\n' "$r"; done)

## 清理（实例起过之后）
    docker compose -p supersonic-$SLUG down
    docker volume rm supersonic-${SLUG}_pg_data supersonic-${SLUG}_app_logs 2>/dev/null
（accept-template 的卷按 <project>_pg_data 自动命名；网络与容器名同前缀，down 即清）

## 一键测试命令（hook 就绪后应全部可直接跑）
- 一键入口（角色分层，含时长门禁对照）：bash scripts/test-all.sh unit | integration | smoke | gate
  （Windows/cmd：scripts\test-all.cmd …；依赖已由 hook 装好，不会重复安装；详见 README「一键测试」）
- 前端单测（chat-sdk jest；CI=1 防止进 watch）：cd webapp/packages/chat-sdk && CI=1 pnpm test -- --testPathPattern=<关键字>
- 前端单测（supersonic-fe max jest）：cd webapp && CI=1 pnpm --filter supersonic-fe test
- 前端 tsc：cd webapp && pnpm --filter supersonic-fe tsc
- 前端构建：cd webapp && pnpm build
- 后端：mvn test（JDK17；依赖走共享 ~/.m2）
- e2e（验收通道跑，编码 worker 不跑真 e2e）：bash scripts/test-all.sh e2e（或 cd scripts/e2e && npx playwright test）
EOF
  log "WORKTREE_ENV.md 已生成"
}

# ---------- 步骤 3：前端工具链 + webapp 依赖 ----------
step_begin "fe-deps"
NODE_BIN_FILE=""; toolchain_note=""
declare -a PNPM_RUN=()
find_node() { # → 设置 NODE_BIN_FILE 与 toolchain_note（local conf → nvm → $NODE_HOME → 候选目录 → PATH/where 兜底）
  local cand c
  if [ -n "${ORCA_SETUP_NODE_BIN:-}" ]; then
    cand=$(norm_path "$ORCA_SETUP_NODE_BIN")
    if [ -f "$cand" ]; then c="$cand"; else c=$(node_in_dir "$cand"); fi
    if [ -n "${c:-}" ]; then NODE_BIN_FILE="$c"; toolchain_note="ORCA_SETUP_NODE_BIN 指定"; return 0; fi
    warn "ORCA_SETUP_NODE_BIN 未找到 node（${ORCA_SETUP_NODE_BIN}）→ 继续按候选查找"
  fi
  # nvm（POSIX 布局）→ nvm-windows 布局 → 候选目录（worktree-setup.conf / setup.local.conf）
  for cand in \
    "$nvm_dir/versions/node/v$ORCA_SETUP_NODE_VERSION/bin" \
    "${NVM_HOME:-$HOME/AppData/Roaming/nvm}/v$ORCA_SETUP_NODE_VERSION" \
    "$HOME/AppData/Roaming/nvm/v$ORCA_SETUP_NODE_VERSION" \
    ${NODE_HOME:+"$(norm_path "$NODE_HOME")"} \
    $ORCA_SETUP_NODE_CANDIDATE_DIRS; do
    [ -n "$cand" ] || continue
    if c=$(node_in_dir "$cand"); then
      NODE_BIN_FILE="$c"
      case "$cand" in
        "$nvm_dir"/versions/node/*) toolchain_note="nvm v$ORCA_SETUP_NODE_VERSION" ;;
        *) toolchain_note="候选目录 $(norm_path "$cand")" ;;
      esac
      return 0
    fi
  done
  # 兜底：PATH 里的 node / Windows `where node`
  if c=$(resolve_cmd node); then NODE_BIN_FILE="$c"; toolchain_note="PATH node 兜底（未命中候选目录）"; return 0; fi
  if command -v where.exe >/dev/null 2>&1; then
    c=$(where.exe node 2>/dev/null | head -n1 | tr -d '\r')
    if [ -n "$c" ] && [ -f "$c" ]; then NODE_BIN_FILE="$c"; toolchain_note="where node 兜底"; return 0; fi
  fi
  return 1
}
if find_node; then
  NODE_DIR=$(dirname "$NODE_BIN_FILE")
  PATH="$NODE_DIR:$PATH"; export PATH
fi
find_pnpm() { # → 设置 PNPM_RUN（可执行 + 可选子命令）；优先 pnpm（含 .cmd/.exe），退化 corepack pnpm
  local c d
  if [ -n "$NODE_BIN_FILE" ]; then
    d=$(dirname "$NODE_BIN_FILE")
    for c in "$d/pnpm" "$d/pnpm.cmd" "$d/pnpm.exe" "$d/bin/pnpm"; do
      [ -f "$c" ] && { PNPM_RUN=("$c"); return 0; }
    done
  fi
  if c=$(resolve_cmd pnpm); then PNPM_RUN=("$c"); return 0; fi
  if [ -n "$NODE_BIN_FILE" ]; then
    d=$(dirname "$NODE_BIN_FILE")
    for c in "$d/corepack" "$d/corepack.cmd" "$d/corepack.exe"; do
      [ -f "$c" ] && { PNPM_RUN=("$c" pnpm); return 0; }
    done
  fi
  if c=$(resolve_cmd corepack); then PNPM_RUN=("$c" pnpm); return 0; fi
  return 1
}
find_pnpm
NODE_V=$(command -v node >/dev/null 2>&1 && node -v 2>/dev/null || echo missing)
if [ "${#PNPM_RUN[@]}" -eq 0 ]; then
  step_end FAIL "找不到 pnpm / corepack（候选目录、nvm 与系统 PATH 均无，node=${NODE_V}）；可用 local conf 设 ORCA_SETUP_NODE_BIN"; mark_fail
elif [ ! -d "$WT/$ORCA_SETUP_WEBAPP_DIR" ]; then
  step_end WARN "webapp 目录不存在（${ORCA_SETUP_WEBAPP_DIR}），跳过前端安装"
else
  PNPM_V=$(cd "${TMPDIR:-/tmp}" 2>/dev/null && "${PNPM_RUN[@]}" -v 2>/dev/null | tr -d '\r' || echo '?') # 中立目录探测：仓库/home 里的 pnpm-workspace.yaml 会让 -v 报错
  PNPM_MAJOR=${PNPM_V%%.*}
  tool_warn=""
  case "$NODE_V" in
    v$ORCA_SETUP_NODE_VERSION) ;;
    v*) [ "$NODE_V" != "missing" ] && tool_warn="node=${NODE_V}≠约定 $ORCA_SETUP_NODE_VERSION " ;;
  esac
  [ "$PNPM_MAJOR" = "$ORCA_SETUP_PNPM_MAJOR" ] || tool_warn="${tool_warn}pnpm=${PNPM_V}≠约定 $ORCA_SETUP_PNPM_MAJOR.x"
  if [ -n "$tool_warn" ]; then tool_warn="（工具链偏离约定：${tool_warn}；来源 ${toolchain_note}）"; else tool_warn="（${toolchain_note}）"; fi
  log "webapp pnpm install（offline 优先）… node=$NODE_V pnpm=$PNPM_V（${PNPM_RUN[*]}） $tool_warn"
  if ( cd "$WT/$ORCA_SETUP_WEBAPP_DIR" && "${PNPM_RUN[@]}" install --offline --frozen-lockfile ); then
    FE_STATUS="PASS"; FE_NOTE="pnpm install --offline --frozen-lockfile 成功 $tool_warn"
  else
    warn "离线安装失败（缓存缺包或锁不匹配）→ 联网重试 --frozen-lockfile --prefer-offline"
    if ( cd "$WT/$ORCA_SETUP_WEBAPP_DIR" && "${PNPM_RUN[@]}" install --frozen-lockfile --prefer-offline ); then
      FE_STATUS="PASS"; FE_NOTE="离线失败后联网重试成功 $tool_warn"
    else
      FE_STATUS="FAIL"; FE_NOTE="pnpm install 联网重试仍失败 $tool_warn"; mark_fail
    fi
  fi
  lock_restored=""
  for lf in $ORCA_SETUP_LOCKFILES; do
    [ -n "$lf" ] || continue
    if [ -n "$(git -C "$WT" status --porcelain -- "$lf" 2>/dev/null)" ]; then
      git -C "$WT" restore -- "$lf" 2>/dev/null \
        && lock_restored="$lock_restored $lf(已还原)" || lock_restored="$lock_restored $lf(改动!还原失败)"
    fi
  done
  [ -n "$lock_restored" ] && FE_NOTE="${FE_NOTE}；锁文件被安装改动：$lock_restored"
  step_end "$FE_STATUS" "$FE_NOTE"
fi

# ---------- 步骤 4：e2e 依赖 ----------
step_begin "e2e-deps"
E2EDIR="$WT/$ORCA_SETUP_E2E_DIR"
# playwright 要求 node ≥20：优先用 nvm 的 ORCA_SETUP_E2E_NODE_VERSION 版本（缺该版本则回退当前 PATH node）
e2e_node_note=""
if [ -n "$ORCA_SETUP_E2E_NODE_VERSION" ]; then
  # 主版本号前缀匹配已装的最高版本（conf 写 "20" 可命中 v20.10.0 等）
  best_e=$(ls -1 "$nvm_dir/versions/node" 2>/dev/null | grep -E "^v${ORCA_SETUP_E2E_NODE_VERSION}\." | sort -V | tail -n1)
  best_epath=""
  if [ -n "$best_e" ]; then best_epath=$(node_in_dir "$nvm_dir/versions/node/$best_e/bin"); fi
  if [ -z "$best_epath" ] && [ -d "${NVM_HOME:-$HOME/AppData/Roaming/nvm}" ]; then
    # nvm-windows 布局：<NVM_HOME>/v20.x.y/node.exe
    win_nvm="${NVM_HOME:-$HOME/AppData/Roaming/nvm}"
    best_w=$(ls -1 "$win_nvm" 2>/dev/null | grep -E "^v${ORCA_SETUP_E2E_NODE_VERSION}\." | sort -V | tail -n1)
    [ -n "$best_w" ] && best_epath=$(node_in_dir "$win_nvm/$best_w") && best_e="$best_w"
  fi
  if [ -n "$best_epath" ]; then
    PATH="$(dirname "$best_epath"):$PATH"; export PATH
    e2e_node_note="e2e node=$best_e；"
  fi
fi
E2E_NODE_V=$(command -v node >/dev/null 2>&1 && node -v 2>/dev/null || echo missing)
case "$E2E_NODE_V" in v2[0-9]*|v3[0-9]*) ;; *) e2e_node_note="${e2e_node_note}node=${E2E_NODE_V}（playwright 需 ≥20；npm 只告警，跑 e2e 若报引擎错需换 node）；" ;; esac
# playwright 可执行文件（Windows 下 npm 生成 .cmd 与 sh 两份，二者任一存在即视为已装）
pw_bin() {
  local c
  for c in "$E2EDIR/node_modules/.bin/playwright" "$E2EDIR/node_modules/.bin/playwright.cmd" "$E2EDIR/node_modules/.bin/playwright.exe"; do
    [ -f "$c" ] && { printf '%s' "$c"; return 0; }
  done
  return 1
}
if [ ! -d "$E2EDIR" ]; then
  step_end SKIP "无 ${ORCA_SETUP_E2E_DIR}，跳过"
elif [ -n "$(pw_bin)" ]; then
  step_end SKIP "playwright 已就绪（node_modules 存在；删除后重跑可强制重装）"
elif ! NPM=$(resolve_cmd npm); then
  step_end FAIL "npm 不可用（未随 node 进入 PATH，也未找到 npm.cmd）"; mark_fail
else
  e2e_note=""
  # package-lock.json 被 gitignore：新 worktree 没有 → 从主检出补拷（只补缺），保证 npm ci 可复现安装
  if [ ! -f "$E2EDIR/package-lock.json" ] && [ -n "$MAIN_ROOT" ] && [ "$MAIN_IS_SELF" != 1 ] \
     && [ -f "$MAIN_ROOT/$ORCA_SETUP_E2E_DIR/package-lock.json" ]; then
    cp -p "$MAIN_ROOT/$ORCA_SETUP_E2E_DIR/package-lock.json" "$E2EDIR/package-lock.json" \
      && e2e_note="lock 从主检出补拷；" || e2e_note="lock 补拷失败；"
  fi
  if [ -f "$E2EDIR/package-lock.json" ]; then
    if ( cd "$E2EDIR" && "$NPM" ci --prefer-offline ); then
      E2E_STATUS="PASS"; E2E_NOTE="${e2e_node_note}${e2e_note}npm ci --prefer-offline 成功（node=${E2E_NODE_V}）"
    else
      E2E_STATUS="FAIL"; E2E_NOTE="${e2e_node_note}${e2e_note}npm ci 失败（lock 与 package.json 不一致或网络/缓存问题）"; mark_fail
    fi
  else
    warn "无 package-lock.json（主检出也没有）→ 退回 npm install --prefer-offline（会在 worktree 生成 lock，gitignored）"
    if ( cd "$E2EDIR" && "$NPM" install --prefer-offline ); then
      E2E_STATUS="PASS"; E2E_NOTE="${e2e_node_note}npm install --prefer-offline 成功（无 lock，版本按 package.json range 解析；node=${E2E_NODE_V}）"
    else
      E2E_STATUS="FAIL"; E2E_NOTE="${e2e_node_note}npm install 失败"; mark_fail
    fi
  fi
  # playwright 浏览器：.env.e2e 的 E2E_CHROME_PATH 非空且文件存在时用本机 Chrome，无需自带 chromium；
  # 否则核对自带 chromium 是否已装（浏览器缓存按用户共享，通常主检出装过即命中），缺则尽力安装
  if [ "$E2E_STATUS" != "FAIL" ]; then
    chrome_path=$(get_kv "$WT/.env.e2e" E2E_CHROME_PATH)
    [ -n "$chrome_path" ] && chrome_path=$(norm_path "$chrome_path")
    if [ -n "$chrome_path" ] && [ -f "$chrome_path" ]; then
      log "E2E_CHROME_PATH 已配置且存在（本机 Chrome：${chrome_path}），跳过自带 chromium 核对"
    elif [ -n "$chrome_path" ]; then
      warn "E2E_CHROME_PATH 指向的文件不存在（${chrome_path}；路径写法已由 norm_path 归一，请确认文件确实存在）；仍继续核对自带 chromium"
      chrome_path=""
    fi
    if [ -z "$chrome_path" ]; then
      for cand in "${ORCA_SETUP_BROWSER_CANDIDATES[@]}"; do
        cand_n=$(norm_path "$cand")
        if [ -f "$cand_n" ]; then
          log "提示：检测到本机浏览器 ${cand_n}（未写入 .env.e2e）；如需复用它可在主检出 .env.e2e 设 E2E_CHROME_PATH 或走 setup.local.conf"
          break
        fi
      done
      if ( cd "$E2EDIR" && node -e "try{const {chromium}=require('@playwright/test');const fs=require('fs');process.exit(fs.existsSync(chromium.executablePath())?0:1)}catch(e){process.exit(2)}" ); then
        log "playwright chromium 已就绪（共享浏览器缓存命中）"
      else
        warn "playwright chromium 缺失 → 尽力安装（浏览器缓存按用户共享，通常只装一次）"
        pw_run=$(pw_bin)
        if [ -n "$pw_run" ] && ( cd "$E2EDIR" && "$pw_run" install chromium ); then
          E2E_NOTE="${E2E_NOTE}；chromium 已安装"
        else
          E2E_NOTE="${E2E_NOTE}；chromium 安装失败（WARN：不阻断 jest/tsc/build/mvn，跑 e2e 前需补）"
        fi
      fi
    fi
  fi
  step_end "$E2E_STATUS" "$E2E_NOTE"
fi

# ---------- 步骤 5：后端就绪检查 ----------
step_begin "be-check"
# JAVA_HOME 候选（仅候选，不写死本机路径；已有 JAVA_HOME 不动）
if [ -z "${JAVA_HOME:-}" ]; then
  for cand in $ORCA_SETUP_JAVA_CANDIDATE_DIRS; do
    cand=$(norm_path "$cand")
    if [ -f "$cand/bin/java" ] || [ -f "$cand/bin/java.exe" ]; then JAVA_HOME="$cand"; export JAVA_HOME; break; fi
  done
fi
if [ -n "${JAVA_HOME:-}" ]; then
  JH=$(norm_path "$JAVA_HOME")
  if [ -d "$JH/bin" ]; then PATH="$JH/bin:$PATH"; export PATH; fi
fi
MVN=$(resolve_cmd mvn || true)
JAVA=$(resolve_cmd java || true)
be=""
if [ -n "$MVN" ]; then be="mvn=$("$MVN" -v 2>/dev/null | head -n1 | tr -d '\r' | awk '{print $3}')"; else be="mvn 缺失"; fi
if [ -n "$JAVA" ]; then be="$be java=$("$JAVA" -version 2>&1 | head -n1 | tr -d '\r' | awk '{print $3}')"; else be="$be java 缺失"; fi
[ -n "${JAVA_HOME:-}" ] && be="$be JAVA_HOME=$(norm_path "$JAVA_HOME")"
case "$be" in
  *缺失*) step_end WARN "后端工具不全：${be}（mvn test 需 JDK17+Maven；可在 setup.local.conf 设 JAVA_HOME 或配候选目录，不阻断前端/e2e 准备）" ;;
  *)      step_end PASS "后端工具可用（${be}）；依赖走共享 ~/.m2，无需按 worktree 安装" ;;
esac

# ---------- WORKTREE_ENV.md（env 行就绪后写） ----------
[ -n "${ENV_ROWS+x}" ] || ENV_ROWS=()
write_note_md

# ---------- 步骤 6：派生端口只读冲突核对 ----------
step_begin "conflict-check"
clash=""
for p in "$WEB_PORT" "$PG_PORT" "$THINK_PORT" "$S2SQL_PORT"; do
  [ -n "$p" ] || continue
  port_busy "$p" && clash="$clash $p(本机回环占用)"
  port_excluded "$p" && clash="$clash $p(命中排除表)"
done
DOCKER=$(resolve_cmd docker || true)
if [ -n "$DOCKER" ]; then
  # docker ps 加 10s 上限：容器栈冷启动可能拖到分钟级，只读核对不能卡住整个 hook
  dpf=$(mktemp "${TMPDIR:-/tmp}/orca-setup-dockerps.XXXXXX")
  "$DOCKER" ps --format '{{.Ports}}' > "$dpf" 2>/dev/null &
  dp_pid=$!
  dp_i=0
  while [ "$dp_i" -lt 10 ] && kill -0 "$dp_pid" 2>/dev/null; do sleep 1; dp_i=$((dp_i+1)); done
  kill "$dp_pid" 2>/dev/null
  wait "$dp_pid" 2>/dev/null
  main_ports=$(grep -oE '(0\.0\.0\.0|\[::\]):[0-9]+' "$dpf" 2>/dev/null | grep -oE '[0-9]+$' | sort -un)
  rm -f "$dpf"
  [ "$dp_i" -ge 10 ] && log "docker ps 超 10s 未响应，跳过 docker 侧核对（本机探测已做）"
  for p in "$WEB_PORT" "$PG_PORT" "$THINK_PORT" "$S2SQL_PORT"; do
    [ -n "$p" ] || continue
    printf '%s\n' "$main_ports" | grep -qx "$p" && clash="$clash $p(主栈 docker 已发布)"
  done
else
  log "docker 不可用，跳过 docker 侧只读核对（本机探测已做）"
fi
if [ -n "$clash" ]; then
  step_end FAIL "派生端口与在跑服务冲突：${clash}（重跑 hook 重新派生）"; mark_fail
else
  step_end PASS "派生端口 $WEB_PORT/$PG_PORT/$THINK_PORT/$S2SQL_PORT 无冲突（排除表 ${ORCA_SETUP_PORT_EXCLUDE}；只读核对，未触碰任何容器）"
fi

# ---------- 汇总 ----------
TOTAL=$(( $(date +%s) - STEP_START ))
log "———— setup 汇总（总耗时 ${TOTAL}s；worktree=${WT}）————"
for r in "${STEP_ROWS[@]}"; do
  n=${r%%|*}; rest=${r#*|}
  s=${rest%%|*}; rest=${rest#*|}
  t=${rest%%|*}; m=${rest#*|}
  printf '[orca-setup]   %-13s %-4s %-6s %s\n' "$n" "$s" "$t" "$m"
done
log "派生值：web=$WEB_PORT pg=$PG_PORT compose=supersonic-$SLUG db=supersonic_${DB_SUFFIX} think=$THINK_PORT s2sql=${S2SQL_PORT}（详见 WORKTREE_ENV.md）"
if [ "$ANY_FAIL" = 1 ]; then
  die "存在 FAIL 步骤：worktree 环境未就绪（按上方 FAIL 行处理；修完可重跑 bash scripts/orca/setup-worktree.sh，幂等）"
  exit 1
fi
log "worktree 环境就绪：前端 jest/tsc/build、后端 mvn test、e2e 依赖均可直接跑（e2e 执行按守卫/验收通道纪律）"
exit 0
