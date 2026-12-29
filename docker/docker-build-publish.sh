#!/usr/bin/env bash

# Function to execute the build script
execute_build_script() {
  echo "Executing build script: assembly/bin/supersonic-build.sh"
  assembly/bin/supersonic-build.sh
}

# Function to build the Docker image
build_docker_image() {
  local version=$1
  # OCI 溯源标签（item 39）：GIT_COMMIT=源码 commit，BUILD_DATE=RFC3339 构建时刻；
  # 环境变量优先（CI 直接传 GIT_COMMIT），否则本机取 git HEAD
  GIT_COMMIT=${GIT_COMMIT:-$(git rev-parse HEAD 2>/dev/null || echo unknown)}
  BUILD_DATE=${BUILD_DATE:-$(date -u +%Y-%m-%dT%H:%M:%SZ)}
  echo "Building Docker image: supersonic:$version (revision=$GIT_COMMIT)"
  docker buildx build --no-cache --platform linux/amd64,linux/arm64 \
                      --build-arg SUPERSONIC_VERSION=$version \
                      --build-arg GIT_COMMIT=$GIT_COMMIT \
                      --build-arg BUILD_DATE=$BUILD_DATE \
                      -t supersonicbi/supersonic:$version \
                      -t supersonicbi/supersonic:latest \
                      -f docker/Dockerfile \
                      --push .
  if [ $? -ne 0 ]; then
    echo "Docker build failed. Exiting."
    exit 1
  fi
  echo "Docker image supersonic:$version built successfully."
}

# Main script execution
VERSION=$1
if [ -z "$VERSION" ]; then
  echo "Usage: $0 <version>"
  exit 1
fi

execute_build_script
build_docker_image $VERSION