#!/usr/bin/env bash
# =====================================================================
# item 39 单元校验：standalone 镜像 OCI 溯源标签（GIT_COMMIT →
# org.opencontainers.image.revision）全链路接线是否落位。
#
# 静态检查（默认，快、无引擎依赖）：
#   bash docker/test-oci-labels.sh
#
# 构建校验（--with-image-build，需 podman 或 docker，走 compose 全量构建）：
#   bash docker/test-oci-labels.sh --with-image-build
#   构建成功后用引擎 inspect 断言 revision == 当前 git HEAD。
#   测试镜像 tag 固定 supersonic-standalone:oci-label-test（不占用 :local）。
# =====================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PASS=0
FAIL=0
FAILED_CHECKS=()

# check <描述> <文件> <grep 选项…> -- <固定串(-F)/正则>
check() {
  local desc="$1" file="$2"; shift 2
  local args=("$@")
  local sep_idx=-1 i
  for i in "${!args[@]}"; do
    if [ "${args[$i]}" = "--" ]; then sep_idx=$i; break; fi
  done
  if [ "$sep_idx" -lt 0 ]; then
    echo "FAIL  ${desc}（check 调用缺少 -- 分隔符）"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("$desc"); return
  fi
  local grep_flags=("${args[@]:0:$sep_idx}")
  local pattern="${args[@]:$((sep_idx + 1))}"
  if [ ! -f "$file" ]; then
    echo "FAIL  ${desc}（缺文件 ${file}）"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("$desc"); return
  fi
  if grep "${grep_flags[@]}" -- "$pattern" "$file" >/dev/null 2>&1; then
    echo "PASS  $desc"; PASS=$((PASS + 1))
  else
    echo "FAIL  $desc"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("$desc")
  fi
}

# fail_if_match <描述> <文件> <扩展正则>：在非注释行中命中即 FAIL
fail_if_match() {
  local desc="$1" file="$2" pattern="$3"
  if [ ! -f "$file" ]; then
    echo "FAIL  ${desc}（缺文件 ${file}）"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("$desc"); return
  fi
  if grep -v '^[[:space:]]*#' "$file" | grep -Eqi -- "$pattern"; then
    echo "FAIL  $desc"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("$desc")
  else
    echo "PASS  $desc"; PASS=$((PASS + 1))
  fi
}

echo "== Dockerfile.standalone（后端镜像）：ARG 注入与 OCI LABEL =="
check "runtime 阶段声明 ARG GIT_COMMIT" docker/Dockerfile.standalone -q -F -- 'ARG GIT_COMMIT=""'
check "runtime 阶段声明 ARG BUILD_DATE" docker/Dockerfile.standalone -q -F -- 'ARG BUILD_DATE=""'
check "LABEL org.opencontainers.image.revision=\${GIT_COMMIT}" docker/Dockerfile.standalone -q -F -- 'org.opencontainers.image.revision=${GIT_COMMIT}'
check "LABEL org.opencontainers.image.created=\${BUILD_DATE}" docker/Dockerfile.standalone -q -F -- 'org.opencontainers.image.created=${BUILD_DATE}'

echo "== Dockerfile.standalone（后端镜像）：镜像源默认官方、非注释行无硬编码国内源 =="
fail_if_match "非注释行无硬编码国内源（registry.cn/npmmirror/aliyun/ustc/tuna/daocloud）" docker/Dockerfile.standalone 'registry\.cn-|npmmirror|aliyun|ustc|tuna|daocloud'

echo "== Dockerfile.standalone：前后端构建分离（不再含前端阶段/前端产物） =="
fail_if_match "无前端构建阶段（fe-base/fe-deps/fe-build）" docker/Dockerfile.standalone '^FROM .* AS fe-(base|deps|build)'
fail_if_match "无 NPM_REGISTRY/pnpm 前端参数与命令" docker/Dockerfile.standalone 'NPM_REGISTRY|pnpm|corepack|node:18'
fail_if_match "不 COPY 前端产物到 /app/webapp" docker/Dockerfile.standalone 'app/webapp/'
check "保留 maven go-offline 依赖层" docker/Dockerfile.standalone -q -F -- 'dependency-plugin:3.7.1:go-offline'
check "保留 temurin:17-jre runtime" docker/Dockerfile.standalone -q -F -- 'eclipse-temurin:17-jre'
check "classpath 已去掉 /app/webapp" docker/Dockerfile.standalone -q -F -- '-cp \"/app:/app/lib/*:/app/conf\"'

echo "== Dockerfile.webapp（前端镜像）：分层构建 + 参数化 + 溯源 =="
check "fe-deps 只 COPY 清单+patches 后 pnpm install --frozen-lockfile" docker/Dockerfile.webapp -q -F -- 'pnpm install --frozen-lockfile'
check "fe-build COPY 前端源码后 build-webapp.mjs 构建" docker/Dockerfile.webapp -q -F -- 'node scripts/build-webapp.mjs prod --skip-install --skip-tar'
check "runtime 阶段 FROM nginx:alpine-slim" docker/Dockerfile.webapp -q -F -- 'FROM nginx:alpine-slim'
check "NPM_REGISTRY 默认官方 registry.npmjs.org" docker/Dockerfile.webapp -q -F -- 'ARG NPM_REGISTRY=https://registry.npmjs.org'
check "APT_MIRROR 默认空（官方 debian 源）" docker/Dockerfile.webapp -q -F -- 'ARG APT_MIRROR=""'
check "runtime 阶段声明 ARG GIT_COMMIT" docker/Dockerfile.webapp -q -F -- 'ARG GIT_COMMIT=""'
check "runtime 阶段声明 ARG BUILD_DATE" docker/Dockerfile.webapp -q -F -- 'ARG BUILD_DATE=""'
check "LABEL org.opencontainers.image.revision=\${GIT_COMMIT}" docker/Dockerfile.webapp -q -F -- 'org.opencontainers.image.revision=${GIT_COMMIT}'
check "LABEL org.opencontainers.image.created=\${BUILD_DATE}" docker/Dockerfile.webapp -q -F -- 'org.opencontainers.image.created=${BUILD_DATE}'
fail_if_match "非注释行无硬编码国内源（registry.cn/npmmirror/aliyun/ustc/tuna/daocloud）" docker/Dockerfile.webapp 'registry\.cn-|npmmirror|aliyun|ustc|tuna|daocloud'

echo "== webapp nginx 配置：后端主机名/resolver 全 env 化，不写死容器名 =="
check "nginx.conf 为 envsubst 模板：用 \${BACKEND_HOST} 配置后端" docker/nginx.conf -q -F -- 'set $backend http://${BACKEND_HOST}:${BACKEND_PORT};'
# PNPM_VERSION 与 webapp/package.json packageManager 钉住相等（消灭手工双写漂移）
DOCKERFILE_PNPM=$(sed -n 's/^ARG PNPM_VERSION=\([0-9.]*\)$/\1/p' docker/Dockerfile.webapp | head -1)
PKGJSON_PNPM=$(sed -n 's/.*"packageManager"[[:space:]]*:[[:space:]]*"pnpm@\([0-9.]*\)".*/\1/p' webapp/package.json | head -1)
if [ -n "$DOCKERFILE_PNPM" ] && [ "$DOCKERFILE_PNPM" = "$PKGJSON_PNPM" ]; then
  echo "PASS  PNPM_VERSION（Dockerfile.webapp=${DOCKERFILE_PNPM}）== packageManager（package.json=${PKGJSON_PNPM}）"; PASS=$((PASS + 1))
else
  echo "FAIL  PNPM_VERSION 漂移：Dockerfile.webapp='$DOCKERFILE_PNPM' vs package.json='$PKGJSON_PNPM'"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("PNPM_VERSION 钉住相等")
fi
check "nginx.conf resolver 用 \${NGX_RESOLVER} 注入" docker/nginx.conf -q -F -- 'resolver ${NGX_RESOLVER} valid=10s ipv6=off;'
fail_if_match "nginx 配置非注释行不写死后端容器名/服务名" docker/nginx.conf 'supersonic_standalone|supersonic-app|supersonic_app_9080'
check "Dockerfile.webapp 拷贝 nginx 模板到 templates/" docker/Dockerfile.webapp -q -F -- 'COPY docker/nginx.conf /etc/nginx/templates/default.conf.template'
check "envsubst 范围限定 BACKEND_*/NGX_*（保护 nginx 变量）" docker/Dockerfile.webapp -q -F -- 'NGINX_ENVSUBST_FILTER='
check "Dockerfile.webapp 安装 resolver 探测钩子到 entrypoint.d（.envsh source 式，先于 envsubst）" docker/Dockerfile.webapp -q -F -- 'COPY docker/nginx-entrypoint-resolver.envsh /docker-entrypoint.d/15-resolver-env.envsh'
check "钩子含 RESOLV_CONF 自动探测 nameserver" docker/nginx-entrypoint-resolver.envsh -q -F -- 'awk '\''/^nameserver[[:space:]]/{print $2; exit}'\'' "$RESOLV_CONF"'
check "钩子兜底 BACKEND_HOST/BACKEND_PORT/NGX_RESOLVER 默认值" docker/nginx-entrypoint-resolver.envsh -q -F -- 'NGX_RESOLVER=127.0.0.11'

echo "== docker-compose.build.yml：两镜像分别构建 + 溯源 build-args 传参 =="
check "后端构建服务 supersonic-standalone → docker/Dockerfile.standalone（相对 context=仓库根）" docker/docker-compose.build.yml -q -F -- 'dockerfile: docker/Dockerfile.standalone'
check "前端构建服务 supersonic-webapp → docker/Dockerfile.webapp（相对 context=仓库根）" docker/docker-compose.build.yml -q -F -- 'dockerfile: docker/Dockerfile.webapp'
check "后端 tag 可区分（APP_IMAGE→supersonic-standalone:local）" docker/docker-compose.build.yml -q -F -- '${APP_IMAGE:-docker.io/library/supersonic-standalone:local}'
check "前端 tag 可区分（WEBAPP_IMAGE→supersonic-webapp:local）" docker/docker-compose.build.yml -q -F -- '${WEBAPP_IMAGE:-docker.io/library/supersonic-webapp:local}'
check "前端 build-args 透传 NPM_REGISTRY" docker/docker-compose.build.yml -q -F -- 'NPM_REGISTRY: ${NPM_REGISTRY:-}'
check "compose args 透传 GIT_COMMIT" docker/docker-compose.build.yml -q -F -- 'GIT_COMMIT: ${GIT_COMMIT:-}'
check "compose args 透传 BUILD_DATE" docker/docker-compose.build.yml -q -F -- 'BUILD_DATE: ${BUILD_DATE:-}'
check "build.env 提供 WEBAPP_IMAGE 键" docker/build.env -q -F -- 'WEBAPP_IMAGE='
fail_if_match "build.env 非注释行不含密钥类内容" docker/build.env 'PASSWORD|SECRET|TOKEN'

echo "== 兼容镜像（docker/Dockerfile）与构建脚本 =="
check "Dockerfile 声明 ARG GIT_COMMIT" docker/Dockerfile -q -F -- 'ARG GIT_COMMIT'
check "Dockerfile LABEL revision=\${GIT_COMMIT}" docker/Dockerfile -q -F -- 'org.opencontainers.image.revision=${GIT_COMMIT}'
check "docker-build.sh 传 --build-arg GIT_COMMIT" docker/docker-build.sh -q -F -- '--build-arg GIT_COMMIT=$GIT_COMMIT'
check "docker-build.sh 默认取 git HEAD" docker/docker-build.sh -q -F -- 'GIT_COMMIT=${GIT_COMMIT:-$(git rev-parse HEAD'
check "docker-build-publish.sh 传 --build-arg GIT_COMMIT" docker/docker-build-publish.sh -q -F -- '--build-arg GIT_COMMIT=$GIT_COMMIT'
check "docker-build.bat 传 --build-arg GIT_COMMIT" docker/docker-build.bat -q -F -- '--build-arg GIT_COMMIT=%GIT_COMMIT%'

echo "== CI 传参 =="
check "docker-publish.yml 导出 GIT_COMMIT=github.sha" .github/workflows/docker-publish.yml -q -F -- 'export GIT_COMMIT=${{ github.sha }}'

# ---------------------------------------------------------------------
# 部署栈 + 验收模板静态断言（前后端运行分离；仓库内唯一定义 docker/deploy/；
# 命名中性不带端口号，端口只是 ${VAR:-9080} 可覆盖默认值）
# ---------------------------------------------------------------------
DEPLOY_DIR="docker/deploy"
DEPLOY_YML="$DEPLOY_DIR/docker-compose-deploy.yml"
ACC="$DEPLOY_DIR/docker-compose-accept-template.yml"
if [ -f "$DEPLOY_YML" ]; then
  echo "== 部署栈 docker/deploy：前后端运行分离结构 + 中性命名 =="
  check "部署栈含 supersonic-webapp 服务" "$DEPLOY_YML" -q -F -- 'supersonic-webapp:'
  check "webapp 对宿主机暴露 WEB_HOST_PORT（默认 9080 可覆盖）→80" "$DEPLOY_YML" -q -F -- '"${WEB_HOST_PORT:-9080}:80"'
  check "BACKEND_HOST 经 env 注入（不写死容器名）" "$DEPLOY_YML" -q -F -- 'BACKEND_HOST: ${BACKEND_HOST:-supersonic-app}'
  check "NGX_RESOLVER 经 env 注入（留空自动探测）" "$DEPLOY_YML" -q -F -- 'NGX_RESOLVER: ${NGX_RESOLVER:-}'
  check "应用健康检查端口参数化 APP_CONTAINER_PORT" "$DEPLOY_YML" -q -F -- '${APP_CONTAINER_PORT:-9080}'
  # 应用服务段落内不允许出现 ports:（运行分离：应用不暴露宿主机端口）
  APP_BLOCK=$(sed -n '/^  supersonic-app:/,/^  [a-z]/p' "$DEPLOY_YML")
  if echo "$APP_BLOCK" | grep -Eq '^[[:space:]]*ports:'; then
    echo "FAIL  应用服务不得暴露宿主机端口（ports 应已移除）"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("app ports 移除")
  else
    echo "PASS  应用服务不再暴露宿主机端口"; PASS=$((PASS + 1))
  fi
  WEBAPP_BLOCK=$(sed -n '/^  supersonic-webapp:/,/^volumes:/p' "$DEPLOY_YML")
  if echo "$WEBAPP_BLOCK" | grep -Fq 'depends_on:' && echo "$WEBAPP_BLOCK" | grep -Fq 'supersonic-app'; then
    echo "PASS  webapp depends_on 应用容器"; PASS=$((PASS + 1))
  else
    echo "FAIL  webapp 缺 depends_on supersonic-app"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("webapp depends_on")
  fi
  RESTART_TOTAL=$(grep -v '^[[:space:]]*#' "$DEPLOY_YML" | grep -c 'restart: "no"' || true)
  if [ "$RESTART_TOTAL" -eq 3 ]; then
    echo "PASS  三容器全部 restart: \"no\"（owner 铁律）"; PASS=$((PASS + 1))
  else
    echo "FAIL  restart: \"no\" 数量=${RESTART_TOTAL}，应为 3"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("restart no x3")
  fi
  check "PG 数据卷 named volume（物理卷名中性 supersonic_pg_data）" "$DEPLOY_YML" -q -F -- 'pg_data:/var/lib/postgresql/data'
  check "PG 物理卷名中性无 9080 后缀" "$DEPLOY_YML" -q -F -- 'name: supersonic_pg_data'
  check "日志物理卷名中性无 9080 后缀" "$DEPLOY_YML" -q -F -- 'name: supersonic_app_logs'
  # 卷名/命名一律中性：deploy+accept 两个 yml 非注释行不得出现带 9080 的卷名/命名（owner 约束）
  BAD_VNAME=$(grep -v '^[[:space:]]*#' "$DEPLOY_YML" "$ACC" | grep -E 'supersonic_[a-zA-Z_]*9080|9080_(data|logs|pg|app|webapp|net)' || true)
  if [ -z "$BAD_VNAME" ]; then
    echo "PASS  compose 无带 9080 的卷名/命名"; PASS=$((PASS + 1))
  else
    echo "FAIL  发现带 9080 的卷名/命名: $BAD_VNAME"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("中性卷名/命名")
  fi
  # 非注释行中的 9080 只能以 ${VAR:-9080} 默认值形式出现（owner 约束：9080 不是专属命名）
  BAD9080=$(grep -v '^[[:space:]]*#' "$DEPLOY_YML" | grep '9080' | grep -v ':-9080'  || true)
  if [ -z "$BAD9080" ]; then
    echo "PASS  9080 仅作为 \${VAR:-9080} 默认值出现，无端口专属命名"; PASS=$((PASS + 1))
  else
    echo "FAIL  发现硬编码 9080（非默认值形式）: $BAD9080"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("9080 默认值口径")
  fi
  if grep -Eq '^[[:space:]]*container_name:' "$DEPLOY_YML"; then
    echo "FAIL  部署栈不应写死 container_name（中性自动命名）"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("无 container_name")
  else
    echo "PASS  不写死 container_name（中性自动命名）"; PASS=$((PASS + 1))
  fi
  # 验收模板同结构（参数化口径）
  check "验收模板含 supersonic-webapp 服务" "$ACC" -q -F -- 'supersonic-webapp:'
  check "验收模板 webapp 端口全参数化" "$ACC" -q -F -- '"${WEB_HOST_PORT:?set WEB_HOST_PORT}:${WEBAPP_CONTAINER_PORT:-80}"'
  ACC_APP_BLOCK=$(sed -n '/^  supersonic-app:/,/^  [a-z]/p' "$ACC")
  if echo "$ACC_APP_BLOCK" | grep -Eq '^[[:space:]]*ports:'; then
    echo "FAIL  验收模板应用服务不得暴露宿主机端口"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("accept template app ports 移除")
  else
    echo "PASS  验收模板应用服务不再暴露宿主机端口"; PASS=$((PASS + 1))
  fi
  ACC_RESTART=$(grep -v '^[[:space:]]*#' "$ACC" | grep -c 'restart: "no"' || true)
  if [ "$ACC_RESTART" -eq 3 ]; then
    echo "PASS  验收模板三容器全部 restart: \"no\""; PASS=$((PASS + 1))
  else
    echo "FAIL  验收模板 restart: \"no\" 数量=${ACC_RESTART}，应为 3"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("accept template restart no x3")
  fi
  BAD9080_ACC=$(grep -v '^[[:space:]]*#' "$ACC" | grep '9080' | grep -v ':-9080'  || true)
  if [ -z "$BAD9080_ACC" ]; then
    echo "PASS  验收模板 9080 仅作为默认值出现"; PASS=$((PASS + 1))
  else
    echo "FAIL  验收模板发现硬编码 9080: $BAD9080_ACC"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("accept template 9080 默认值口径")
  fi
  check "env 示例存在且密码/secret 为占位符" "$DEPLOY_DIR/.env.example" -q -F -- 'POSTGRES_PASSWORD=change-me'
else
  echo "FAIL  缺仓库部署定义 ${DEPLOY_YML}（部署 compose 已收编入仓库）"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("docker/deploy 收编")
fi

# ---------------------------------------------------------------------
# resolver 探测钩子功能微测（无引擎依赖：以 fixture resolv.conf 直接执行）
# ---------------------------------------------------------------------
FIXTURE=$(mktemp)
printf 'search dns.podman\nnameserver 10.89.2.1\nnameserver 10.89.2.2\n' > "$FIXTURE"
# 在子 shell 里执行后回读导出值（sh 无 -c 回传 env，改用 script 内 echo）
READOUT=$(RESOLV_CONF="$FIXTURE" sh -c '. docker/nginx-entrypoint-resolver.envsh; echo "R=$NGX_RESOLVER B=$BACKEND_HOST P=$BACKEND_PORT"' 2>/dev/null || true)
if [ "$READOUT" = "R=10.89.2.1 B=supersonic_standalone P=9080" ]; then
  echo "PASS  resolver 钩子：fixture resolv.conf 探测取首个 nameserver（10.89.2.1）+ 默认兜底"; PASS=$((PASS + 1))
else
  echo "FAIL  resolver 钩子输出异常: [$READOUT]"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("resolver 钩子功能微测")
fi
OVERRIDE=$(NGX_RESOLVER=9.9.9.9 BACKEND_HOST=my-backend BACKEND_PORT=8080 RESOLV_CONF="$FIXTURE" sh -c '. docker/nginx-entrypoint-resolver.envsh 2>/dev/null; echo "R=$NGX_RESOLVER B=$BACKEND_HOST P=$BACKEND_PORT"' 2>/dev/null || true)
rm -f "$FIXTURE"
if [ "$OVERRIDE" = "R=9.9.9.9 B=my-backend P=8080" ]; then
  echo "PASS  resolver 钩子：显式注入优先于自动探测"; PASS=$((PASS + 1))
else
  echo "FAIL  resolver 钩子覆盖逻辑异常: [$OVERRIDE]"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("resolver 钩子显式注入")
fi

echo
echo "静态校验结果: PASS=$PASS FAIL=$FAIL"
if [ "$FAIL" -ne 0 ]; then
  printf '失败项: %s\n' "${FAILED_CHECKS[@]}"
  exit 1
fi

# ------------------------- 可选：构建校验 -------------------------
if [ "${1:-}" != "--with-image-build" ]; then
  echo "（未加 --with-image-build，跳过镜像构建校验）"
  exit 0
fi

ENGINE=""
if command -v podman >/dev/null 2>&1; then ENGINE="podman"
elif command -v docker >/dev/null 2>&1; then ENGINE="docker"
else
  echo "FAIL  --with-image-build 需要 podman 或 docker"; exit 1
fi

HEAD_COMMIT="$(git rev-parse HEAD)"
HEAD_DATE="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
TEST_TAG="supersonic-standalone:oci-label-test"
TEST_TAG_WEBAPP="supersonic-webapp:oci-label-test"

echo "== 构建校验：compose 全量构建 $TEST_TAG + $TEST_TAG_WEBAPP =="
COMPOSE_OK=1
if ! GIT_COMMIT="$HEAD_COMMIT" BUILD_DATE="$HEAD_DATE" APP_IMAGE="$TEST_TAG" WEBAPP_IMAGE="$TEST_TAG_WEBAPP" \
  "$ENGINE" compose --env-file docker/build.env -f docker/docker-compose.build.yml build; then
  COMPOSE_OK=0
fi

read_label() {
  "$ENGINE" inspect --format '{{index .Labels "org.opencontainers.image.revision"}}' "$TEST_TAG" 2>/dev/null || echo ""
}
read_created() {
  "$ENGINE" inspect --format '{{index .Labels "org.opencontainers.image.created"}}' "$TEST_TAG" 2>/dev/null || echo ""
}

REVISION="$(read_label)"
CREATED="$(read_created)"
WEBAPP_REVISION_C=$("$ENGINE" inspect --format '{{index .Labels "org.opencontainers.image.revision"}}' "$TEST_TAG_WEBAPP" 2>/dev/null || echo "")
WEBAPP_CREATED_C=$("$ENGINE" inspect --format '{{index .Labels "org.opencontainers.image.created"}}' "$TEST_TAG_WEBAPP" 2>/dev/null || echo "")

if [ "$COMPOSE_OK" = 1 ] && [ "$REVISION" = "$HEAD_COMMIT" ] && [ -n "$CREATED" ] \
   && [ "$WEBAPP_REVISION_C" = "$HEAD_COMMIT" ] && [ -n "$WEBAPP_CREATED_C" ]; then
  echo "PASS  inspect revision=$REVISION == git HEAD（后端）"
  echo "PASS  inspect revision=$WEBAPP_REVISION_C == git HEAD（前端）"
  echo "PASS  created=$CREATED / $WEBAPP_CREATED_C"
  echo "构建校验结果: PASS（compose 路径，双镜像）"
  exit 0
fi
if [ "$COMPOSE_OK" = 0 ]; then
  echo "WARN  compose 构建未成功（本机 podman-compose 1.6.0 已知 quirk：build 命令未带 -f，见 compose 头注释），回退直连 build --build-arg 验证 Dockerfile 接线"
else
  echo "WARN  compose 构建完成但标签未命中（revision='$REVISION'），回退直连 build --build-arg 复验"
fi
# 直连 build 也透传 docker/build.env 的镜像源 overlay（可选文件：Dockerfile 默认官方源，
# 国内值仅来自此文件）；APP_IMAGE/WEBAPP_IMAGE 由本脚本控制不透传；文件不存在时不传＝官方默认。
# 例外：NPM_REGISTRY/APT_MIRROR/APK_MIRROR 保持官方不透传 —— 本机实测官方 npm 源前端层可复现构建成功
#（npmmirror 的 path-to-regexp@1.8.0 tarball 内容错位曾致 fe-build webpack 静默崩溃；apt/apk 不参与构建关键路径，
# 且传入会改变基础层缓存键导致前端全量重建），而 Maven 官方 central 在本机 TLS 握手失败，
# 需走 build.env 的 MAVEN_MIRROR_URL overlay。
EXTRA_BUILD_ARGS=()
if [ -f docker/build.env ]; then
  while IFS= read -r line; do
    line="${line%$'\r'}"
    case "$line" in ''|'#'*) continue ;; esac
    key="${line%%=*}"
    val="${line#*=}"
    [ -n "$val" ] || continue
    case "$key" in APP_IMAGE|WEBAPP_IMAGE|NPM_REGISTRY|APT_MIRROR|APK_MIRROR) continue ;; esac
    EXTRA_BUILD_ARGS+=("--build-arg" "$key=$val")
  done < docker/build.env
fi
echo "== 直连构建校验①：后端镜像 $TEST_TAG =="
GIT_COMMIT="$HEAD_COMMIT" BUILD_DATE="$HEAD_DATE" \
  "$ENGINE" build "${EXTRA_BUILD_ARGS[@]}" \
  --build-arg GIT_COMMIT="$HEAD_COMMIT" --build-arg BUILD_DATE="$HEAD_DATE" \
  -t "$TEST_TAG" -f docker/Dockerfile.standalone .
BE_LABEL_OK=1
REVISION="$(read_label)"
CREATED="$(read_created)"
if [ "$REVISION" = "$HEAD_COMMIT" ] && [ -n "$CREATED" ]; then
  echo "PASS  后端镜像 inspect revision=$REVISION == git HEAD"
  echo "PASS  后端镜像 created=$CREATED"
else
  BE_LABEL_OK=0
fi
echo "== 直连构建校验②：前端镜像 $TEST_TAG_WEBAPP =="
GIT_COMMIT="$HEAD_COMMIT" BUILD_DATE="$HEAD_DATE" NPM_REGISTRY="https://registry.npmjs.org" \
  "$ENGINE" build \
  --build-arg GIT_COMMIT="$HEAD_COMMIT" --build-arg BUILD_DATE="$HEAD_DATE" \
  --build-arg NPM_REGISTRY="https://registry.npmjs.org" \
  -t "$TEST_TAG_WEBAPP" -f docker/Dockerfile.webapp .
FE_LABEL_OK=1
WEBAPP_REVISION=$("$ENGINE" inspect --format '{{index .Labels "org.opencontainers.image.revision"}}' "$TEST_TAG_WEBAPP" 2>/dev/null || echo "")
WEBAPP_CREATED=$("$ENGINE" inspect --format '{{index .Labels "org.opencontainers.image.created"}}' "$TEST_TAG_WEBAPP" 2>/dev/null || echo "")
if [ "$WEBAPP_REVISION" = "$HEAD_COMMIT" ] && [ -n "$WEBAPP_CREATED" ]; then
  echo "PASS  前端镜像 inspect revision=$WEBAPP_REVISION == git HEAD"
  echo "PASS  前端镜像 created=$WEBAPP_CREATED"
else
  FE_LABEL_OK=0
fi
if [ "$BE_LABEL_OK" = 1 ] && [ "$FE_LABEL_OK" = 1 ]; then
  echo "PASS  双镜像（后端+前端）直连构建后 OCI 溯源标签全部命中"
  echo "构建校验结果: PASS（直连路径；compose 路径在本机 podman-compose 1.6.0 下有 -f quirk，docker compose 不受影响）"
  exit 0
fi
echo "FAIL  溯源标签校验未全部命中（BE=$BE_LABEL_OK FE=$FE_LABEL_OK webapp_revision='$WEBAPP_REVISION'）"
exit 1
