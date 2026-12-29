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
#   2) 前端依赖：node 18.20.7 + pnpm 9（nvm 查找）→ webapp `pnpm install --offline --frozen-lockfile`，
#      离线失败（缓存缺包）才联网重试并说明；锁文件被安装改动时还原。
#   3) e2e 依赖：scripts/e2e 安装（package-lock.json 被 gitignore，先从主检出补拷再 npm ci；
#      无 lock 可拷时 npm install --prefer-offline；playwright 浏览器按 .env.e2e 的
#      E2E_CHROME_PATH 决定是否核对，缺则尽力安装 chromium）。
#   4) 后端就绪检查：mvn/java 可用即 PASS（依赖共享 ~/.m2，无需按 worktree 安装）。
#   5) 汇总：各步耗时与结果表 + 派生值清单 + 派生端口只读冲突核对（docker ps / 本机探测，尽力而为）。
#
# 跨平台边界：bash + 常规 POSIX 工具，macOS/Linux 口径实现；Windows 需 Git Bash 在 PATH
# （orca.yaml 显式以 bash 调起），未在 Windows 实测，详见 templates/orca-hooks/README.md。

set -u

# ---------- 基础 ----------
STEP_START=$(date +%s)
WT="${ORCA_WORKTREE_PATH:-$PWD}"
MAIN_ROOT="${ORCA_ROOT_PATH:-}"
CONF_REL="scripts/orca/worktree-setup.conf"
LOCAL_CONF_REL="scripts/orca/setup.local.conf"

log()  { printf '[orca-setup] %s\n' "$*"; }
warn() { printf '[orca-setup][WARN] %s\n' "$*"; }
die()  { printf '[orca-setup][FAIL] %s\n' "$*" >&2; }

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

# ---------- 参数加载（仓库 conf → 主检出 local → worktree local → 环境变量已天然优先） ----------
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
nvm_dir="${NVM_DIR:-$HOME/.nvm}"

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
port_busy() { # 本机回环探测：连得上=忙（bash /dev/tcp）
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
set_kv() { # $1=file $2=key $3=value（改首处，无则追加；sed 用 | 分隔，值不得含 | 与换行）
  local f="$1" k="$2" v="$3"
  if grep -qE "^${k}=" "$f" 2>/dev/null; then
    sed -i.bak "s|^${k}=.*|${k}=${v}|" "$f" && rm -f "$f.bak"
  else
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
  MAIN_ROOT=$(git -C "$WT" worktree list --porcelain 2>/dev/null | sed -n 's/^worktree //p' | head -n1)
fi
if [ -n "$MAIN_ROOT" ] && [ -d "$MAIN_ROOT" ]; then
  if [ "$MAIN_ROOT" = "$WT" ]; then
    MAIN_IS_SELF=1
    step_end SKIP "ORCA_ROOT_PATH 即本目录（主检出自跑），env 补缺步骤将跳过"
  else
    if [ -n "$ORCA_ROOT_PATH" ]; then src="ORCA_ROOT_PATH 注入"; else src="git worktree list 兜底"; fi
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
  local note derived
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
      set_kv "$dst" E2E_BASE_URL "$(swap_url_port "$(grep -E '^E2E_BASE_URL=' "$dst" | head -n1 | cut -d= -f2-)" "$WEB_PORT")"
      set_kv "$dst" E2E_THINK_MOCK_BASE_URL "$(swap_url_port "$(grep -E '^E2E_THINK_MOCK_BASE_URL=' "$dst" | head -n1 | cut -d= -f2-)" "$THINK_PORT")"
      set_kv "$dst" E2E_S2SQL_MOCK_BASE_URL "$(swap_url_port "$(grep -E '^E2E_S2SQL_MOCK_BASE_URL=' "$dst" | head -n1 | cut -d= -f2-)" "$S2SQL_PORT")"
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
  ENV_ROWS+=("$rel|PASS|已复制并派生改写（${kind}）")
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
- 种子 = worktree 绝对路径；端口段见 scripts/orca/worktree-setup.conf，排除表：$ORCA_SETUP_PORT_EXCLUDE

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
- 前端单测（chat-sdk jest；CI=1 防止进 watch）：cd webapp/packages/chat-sdk && CI=1 pnpm test -- --testPathPattern=<关键字>
- 前端单测（supersonic-fe max jest）：cd webapp && CI=1 pnpm --filter supersonic-fe test
- 前端 tsc：cd webapp && pnpm --filter supersonic-fe tsc
- 前端构建：cd webapp && pnpm build
- 后端：mvn test（JDK17；依赖走共享 ~/.m2）
- e2e（验收通道跑，编码 worker 不跑真 e2e）：cd scripts/e2e && npx playwright test
EOF
  log "WORKTREE_ENV.md 已生成"
}

# ---------- 步骤 3：前端工具链 + webapp 依赖 ----------
step_begin "fe-deps"
NODEBIN=""; PNPM=""; toolchain_note=""
if [ -n "${ORCA_SETUP_NODE_BIN:-}" ] && [ -x "$ORCA_SETUP_NODE_BIN/node" ]; then
  NODEBIN="$ORCA_SETUP_NODE_BIN"; toolchain_note="local conf 指定"
else
  cand="$nvm_dir/versions/node/v$ORCA_SETUP_NODE_VERSION/bin"
  if [ -x "$cand/node" ]; then NODEBIN="$cand"; toolchain_note="nvm v$ORCA_SETUP_NODE_VERSION"; fi
fi
if [ -n "$NODEBIN" ]; then PATH="$NODEBIN:$PATH"; export PATH; fi
if [ -n "$NODEBIN" ] && [ -x "$NODEBIN/pnpm" ]; then PNPM="$NODEBIN/pnpm"
elif command -v pnpm >/dev/null 2>&1; then PNPM=$(command -v pnpm); fi
NODE_V=$(command -v node >/dev/null 2>&1 && node -v || echo missing)
if [ -z "$PNPM" ]; then
  step_end FAIL "找不到 pnpm（nvm v$ORCA_SETUP_NODE_VERSION 与系统 PATH 均无）；可用 local conf 设 ORCA_SETUP_NODE_BIN"; mark_fail
elif [ ! -d "$WT/$ORCA_SETUP_WEBAPP_DIR" ]; then
  step_end WARN "webapp 目录不存在（${ORCA_SETUP_WEBAPP_DIR}），跳过前端安装"
else
  PNPM_V=$(cd "${TMPDIR:-/tmp}" 2>/dev/null && "$PNPM" -v 2>/dev/null || echo '?') # 中立目录探测：仓库/home 里的 pnpm-workspace.yaml 会让 -v 报错
  PNPM_MAJOR=${PNPM_V%%.*}
  tool_warn=""
  case "$NODE_V" in
    v$ORCA_SETUP_NODE_VERSION) ;;
    v*) [ "$NODE_V" != "missing" ] && tool_warn="node=${NODE_V}≠约定 $ORCA_SETUP_NODE_VERSION " ;;
  esac
  [ "$PNPM_MAJOR" = "$ORCA_SETUP_PNPM_MAJOR" ] || tool_warn="${tool_warn}pnpm=${PNPM_V}≠约定 $ORCA_SETUP_PNPM_MAJOR.x"
  if [ -n "$tool_warn" ]; then tool_warn="（工具链偏离约定：${tool_warn}；来源 ${toolchain_note}）"; else tool_warn="（${toolchain_note}）"; fi
  log "webapp pnpm install（offline 优先）… node=$NODE_V pnpm=$PNPM_V $tool_warn"
  if ( cd "$WT/$ORCA_SETUP_WEBAPP_DIR" && "$PNPM" install --offline --frozen-lockfile ); then
    FE_STATUS="PASS"; FE_NOTE="pnpm install --offline --frozen-lockfile 成功 $tool_warn"
  else
    warn "离线安装失败（缓存缺包或锁不匹配）→ 联网重试 --frozen-lockfile --prefer-offline"
    if ( cd "$WT/$ORCA_SETUP_WEBAPP_DIR" && "$PNPM" install --frozen-lockfile --prefer-offline ); then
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
  # 主版本号前缀匹配 nvm 已装的最高版本（conf 写 "20" 可命中 v20.10.0 等）
  best_e=$(ls -1 "$nvm_dir/versions/node" 2>/dev/null | grep -E "^v${ORCA_SETUP_E2E_NODE_VERSION}\." | sort -V | tail -n1)
  if [ -n "$best_e" ] && [ -x "$nvm_dir/versions/node/$best_e/bin/node" ]; then
    PATH="$nvm_dir/versions/node/$best_e/bin:$PATH"; export PATH
    e2e_node_note="e2e node=$best_e(nvm)；"
  fi
fi
E2E_NODE_V=$(command -v node >/dev/null 2>&1 && node -v || echo missing)
case "$E2E_NODE_V" in v2[0-9]*|v3[0-9]*) ;; *) e2e_node_note="${e2e_node_note}node=${E2E_NODE_V}（playwright 需 ≥20；npm 只告警，跑 e2e 若报引擎错需换 node）；" ;; esac
if [ ! -d "$E2EDIR" ]; then
  step_end SKIP "无 ${ORCA_SETUP_E2E_DIR}，跳过"
elif [ -x "$E2EDIR/node_modules/.bin/playwright" ]; then
  step_end SKIP "playwright 已就绪（node_modules 存在；删除后重跑可强制重装）"
elif ! command -v npm >/dev/null 2>&1; then
  step_end FAIL "npm 不可用（未随 node 进入 PATH）"; mark_fail
else
  e2e_note=""
  # package-lock.json 被 gitignore：新 worktree 没有 → 从主检出补拷（只补缺），保证 npm ci 可复现安装
  if [ ! -f "$E2EDIR/package-lock.json" ] && [ -n "$MAIN_ROOT" ] && [ "$MAIN_ROOT" != "$WT" ] \
     && [ -f "$MAIN_ROOT/$ORCA_SETUP_E2E_DIR/package-lock.json" ]; then
    cp -p "$MAIN_ROOT/$ORCA_SETUP_E2E_DIR/package-lock.json" "$E2EDIR/package-lock.json" \
      && e2e_note="lock 从主检出补拷；" || e2e_note="lock 补拷失败；"
  fi
  if [ -f "$E2EDIR/package-lock.json" ]; then
    if ( cd "$E2EDIR" && npm ci --prefer-offline ); then
      E2E_STATUS="PASS"; E2E_NOTE="${e2e_note}npm ci --prefer-offline 成功（node=${E2E_NODE_V}）"
    else
      E2E_STATUS="FAIL"; E2E_NOTE="${e2e_note}npm ci 失败（lock 与 package.json 不一致或网络/缓存问题）"; mark_fail
    fi
  else
    warn "无 package-lock.json（主检出也没有）→ 退回 npm install --prefer-offline（会在 worktree 生成 lock，gitignored）"
    if ( cd "$E2EDIR" && npm install --prefer-offline ); then
      E2E_STATUS="PASS"; E2E_NOTE="${e2e_node_note}npm install --prefer-offline 成功（无 lock，版本按 package.json range 解析；node=${E2E_NODE_V}）"
    else
      E2E_STATUS="FAIL"; E2E_NOTE="${e2e_node_note}npm install 失败"; mark_fail
    fi
  fi
  # playwright 浏览器：.env.e2e 的 E2E_CHROME_PATH 非空时用本机 Chrome，无需自带 chromium；
  # 否则核对自带 chromium 是否已装（浏览器缓存按用户共享，通常主检出装过即命中），缺则尽力安装
  if [ "$E2E_STATUS" != "FAIL" ]; then
    if [ -n "$(grep -E '^E2E_CHROME_PATH=.+' "$WT/.env.e2e" 2>/dev/null | head -n1)" ]; then
      log "E2E_CHROME_PATH 已配置（用本机 Chrome），跳过自带 chromium 核对"
    elif ( cd "$E2EDIR" && node -e "try{const {chromium}=require('@playwright/test');const fs=require('fs');process.exit(fs.existsSync(chromium.executablePath())?0:1)}catch(e){process.exit(2)}" ); then
      log "playwright chromium 已就绪（共享浏览器缓存命中）"
    else
      warn "playwright chromium 缺失 → 尽力安装（浏览器缓存按用户共享，通常只装一次）"
      if ( cd "$E2EDIR" && ./node_modules/.bin/playwright install chromium ); then
        E2E_NOTE="${E2E_NOTE}；chromium 已安装"
      else
        E2E_NOTE="${E2E_NOTE}；chromium 安装失败（WARN：不阻断 jest/tsc/build/mvn，跑 e2e 前需补）"
      fi
    fi
  fi
  step_end "$E2E_STATUS" "$E2E_NOTE"
fi

# ---------- 步骤 5：后端就绪检查 ----------
step_begin "be-check"
be=""
command -v mvn  >/dev/null 2>&1 && be="mvn=$(mvn -v 2>/dev/null | head -n1 | awk '{print $3}')" || be="mvn 缺失"
command -v java >/dev/null 2>&1 && be="$be java=$(java -version 2>&1 | head -n1 | awk '{print $3}')" || be="$be java 缺失"
case "$be" in
  *缺失*) step_end WARN "后端工具不全：${be}（mvn test 需 JDK17+Maven；本机没有则按 owner 环境说明补，不阻断前端/e2e 准备）" ;;
  *)      step_end PASS "后端工具在 PATH（${be}）；依赖走共享 ~/.m2，无需按 worktree 安装" ;;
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
if command -v docker >/dev/null 2>&1; then
  # docker ps 加 10s 上限：容器栈冷启动可能拖到分钟级，只读核对不能卡住整个 hook
  dpf=$(mktemp "${TMPDIR:-/tmp}/orca-setup-dockerps.XXXXXX")
  docker ps --format '{{.Ports}}' > "$dpf" 2>/dev/null &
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
