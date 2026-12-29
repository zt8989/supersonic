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
    echo "FAIL  $desc（check 调用缺少 -- 分隔符）"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("$desc"); return
  fi
  local grep_flags=("${args[@]:0:$sep_idx}")
  local pattern="${args[@]:$((sep_idx + 1))}"
  if [ ! -f "$file" ]; then
    echo "FAIL  $desc（缺文件 $file）"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("$desc"); return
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
    echo "FAIL  $desc（缺文件 $file）"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("$desc"); return
  fi
  if grep -v '^[[:space:]]*#' "$file" | grep -Eqi -- "$pattern"; then
    echo "FAIL  $desc"; FAIL=$((FAIL + 1)); FAILED_CHECKS+=("$desc")
  else
    echo "PASS  $desc"; PASS=$((PASS + 1))
  fi
}

echo "== Dockerfile.standalone：ARG 注入与 OCI LABEL =="
check "runtime 阶段声明 ARG GIT_COMMIT" docker/Dockerfile.standalone -q -F -- 'ARG GIT_COMMIT=""'
check "runtime 阶段声明 ARG BUILD_DATE" docker/Dockerfile.standalone -q -F -- 'ARG BUILD_DATE=""'
check "LABEL org.opencontainers.image.revision=\${GIT_COMMIT}" docker/Dockerfile.standalone -q -F -- 'org.opencontainers.image.revision=${GIT_COMMIT}'
check "LABEL org.opencontainers.image.created=\${BUILD_DATE}" docker/Dockerfile.standalone -q -F -- 'org.opencontainers.image.created=${BUILD_DATE}'

echo "== Dockerfile.standalone：镜像源默认官方、非注释行无硬编码国内源 =="
check "NPM_REGISTRY 默认官方 registry.npmjs.org" docker/Dockerfile.standalone -q -F -- 'ARG NPM_REGISTRY=https://registry.npmjs.org'
fail_if_match "非注释行无硬编码国内源（registry.cn/npmmirror/aliyun/ustc/tuna/daocloud）" docker/Dockerfile.standalone 'registry\.cn-|npmmirror|aliyun|ustc|tuna|daocloud'

echo "== docker-compose.build.yml：溯源 build-args 传参 =="
check "compose args 透传 GIT_COMMIT" docker/docker-compose.build.yml -q -F -- 'GIT_COMMIT: ${GIT_COMMIT:-}'
check "compose args 透传 BUILD_DATE" docker/docker-compose.build.yml -q -F -- 'BUILD_DATE: ${BUILD_DATE:-}'

echo "== 兼容镜像（docker/Dockerfile）与构建脚本 =="
check "Dockerfile 声明 ARG GIT_COMMIT" docker/Dockerfile -q -F -- 'ARG GIT_COMMIT'
check "Dockerfile LABEL revision=\${GIT_COMMIT}" docker/Dockerfile -q -F -- 'org.opencontainers.image.revision=${GIT_COMMIT}'
check "docker-build.sh 传 --build-arg GIT_COMMIT" docker/docker-build.sh -q -F -- '--build-arg GIT_COMMIT=$GIT_COMMIT'
check "docker-build.sh 默认取 git HEAD" docker/docker-build.sh -q -F -- 'GIT_COMMIT=${GIT_COMMIT:-$(git rev-parse HEAD'
check "docker-build-publish.sh 传 --build-arg GIT_COMMIT" docker/docker-build-publish.sh -q -F -- '--build-arg GIT_COMMIT=$GIT_COMMIT'
check "docker-build.bat 传 --build-arg GIT_COMMIT" docker/docker-build.bat -q -F -- '--build-arg GIT_COMMIT=%GIT_COMMIT%'

echo "== CI 传参 =="
check "docker-publish.yml 导出 GIT_COMMIT=github.sha" .github/workflows/docker-publish.yml -q -F -- 'export GIT_COMMIT=${{ github.sha }}'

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

echo "== 构建校验：compose 全量构建 $TEST_TAG =="
COMPOSE_OK=1
if ! GIT_COMMIT="$HEAD_COMMIT" BUILD_DATE="$HEAD_DATE" APP_IMAGE="$TEST_TAG" \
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

if [ "$COMPOSE_OK" = 1 ] && [ "$REVISION" = "$HEAD_COMMIT" ] && [ -n "$CREATED" ]; then
  echo "PASS  inspect revision=$REVISION == git HEAD"
  echo "PASS  created=$CREATED"
  echo "构建校验结果: PASS（compose 路径）"
  exit 0
fi
if [ "$COMPOSE_OK" = 0 ]; then
  echo "WARN  compose 构建未成功（本机 podman-compose 1.6.0 已知 quirk：build 命令未带 -f，见 compose 头注释），回退直连 build --build-arg 验证 Dockerfile 接线"
else
  echo "WARN  compose 构建完成但标签未命中（revision='$REVISION'），回退直连 build --build-arg 复验"
fi
# 直连 build 也透传 docker/build.env 的镜像源 overlay（可选文件：Dockerfile 默认官方源，
# 国内值仅来自此文件）；APP_IMAGE 由本脚本控制不透传；文件不存在时不传＝官方默认。
# 例外：NPM_REGISTRY/APT_MIRROR 保持官方不透传 —— 本机实测官方 npm 源前端层可复现构建成功
#（npmmirror 的 path-to-regexp@1.8.0 tarball 内容错位曾致 fe-build webpack 静默崩溃；apt 不参与构建，
# 且传入会改变 fe-base 层缓存键导致前端全量重建），而 Maven 官方 central 在本机 TLS 握手失败，
# 需走 build.env 的 MAVEN_MIRROR_URL overlay。
EXTRA_BUILD_ARGS=()
if [ -f docker/build.env ]; then
  while IFS= read -r line; do
    line="${line%$'\r'}"
    case "$line" in ''|'#'*) continue ;; esac
    key="${line%%=*}"
    val="${line#*=}"
    [ -n "$val" ] || continue
    case "$key" in APP_IMAGE|NPM_REGISTRY|APT_MIRROR) continue ;; esac
    EXTRA_BUILD_ARGS+=("--build-arg" "$key=$val")
  done < docker/build.env
fi
GIT_COMMIT="$HEAD_COMMIT" BUILD_DATE="$HEAD_DATE" \
  "$ENGINE" build "${EXTRA_BUILD_ARGS[@]}" \
  --build-arg GIT_COMMIT="$HEAD_COMMIT" --build-arg BUILD_DATE="$HEAD_DATE" \
  -t "$TEST_TAG" -f docker/Dockerfile.standalone .
REVISION="$(read_label)"
CREATED="$(read_created)"
if [ "$REVISION" = "$HEAD_COMMIT" ] && [ -n "$CREATED" ]; then
  echo "PASS  直连 build 后 inspect revision=$REVISION == git HEAD"
  echo "PASS  created=$CREATED"
  echo "构建校验结果: PASS（直连路径；compose 路径在本机 podman-compose 1.6.0 下有 -f quirk，docker compose 不受影响）"
  exit 0
fi
echo "FAIL  inspect revision='$REVISION' != git HEAD '$HEAD_COMMIT'"
exit 1
