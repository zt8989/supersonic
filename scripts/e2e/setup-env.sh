#!/usr/bin/env bash
# e2e 环境一键恢复（#71 后续）：mock 启动 / join 夹具重建 / mysql 夹具容器。
# 用法：
#   scripts/e2e/setup-env.sh mocks     # 启动宿主机两个 mock（幂等，端口占用则跳过）
#   scripts/e2e/setup-env.sh mysql     # 确保夹具库容器 supersonic-e2e-mysql 存在并有数据（幂等）
#   scripts/e2e/setup-env.sh fixtures  # 幂等重建实例侧夹具（数据源/模型/数据集/助理6/mock模型）
#   scripts/e2e/setup-env.sh all       # mocks + mysql + fixtures
# 详见 e2e-spec.md「夹具与环境恢复」一节。
set -euo pipefail

DEPLOY_DIR="${SUPERSONIC_DEPLOY_DIR:-$HOME/Documents/workspace/supersonic_deploy}"
ACTION="${1:-all}"
# 环境无关（item 9）：mock 端口/日志路径可注入，缺省保持历史约定值（与 .env.e2e.example 同口径）
OPENAI_MOCK_PORT="${E2E_OPENAI_MOCK_PORT:-18081}"
S2SQL_MOCK_PORT="${E2E_S2SQL_MOCK_PORT:-18001}"
RUN_LOG_DIR="${E2E_RUN_LOG_DIR:-${TMPDIR:-/tmp}}"
# 夹具库容器就绪等待参数（环境无关，item 5：固定 sleep 条件化）
MYSQL_READY_TIMEOUT_S="${MYSQL_READY_TIMEOUT_S:-120}"
MYSQL_READY_POLL_INTERVAL_S="${MYSQL_READY_POLL_INTERVAL_S:-3}"

REPO_FIXTURES_DIR="$(cd "$(dirname "$0")/fixtures" && pwd)"

start_mocks() {
  if ! (echo >/dev/tcp/127.0.0.1/$OPENAI_MOCK_PORT) >/dev/null 2>&1; then
    # 脚本随仓库提供（环境无关：不再依赖部署目录副本 $DEPLOY_DIR/openai_mock.py）
    nohup python3 "$REPO_FIXTURES_DIR/openai_mock.py" "$OPENAI_MOCK_PORT" \
      >"$RUN_LOG_DIR/openai_mock_$OPENAI_MOCK_PORT.log" 2>&1 &
    echo "openai_mock.py started on $OPENAI_MOCK_PORT"
  else
    echo "openai_mock.py already listening on $OPENAI_MOCK_PORT"
  fi
  if ! (echo >/dev/tcp/127.0.0.1/$S2SQL_MOCK_PORT) >/dev/null 2>&1; then
    # golden 回放版 mock（随仓库，读 fixtures/golden/llm-golden.json），不再依赖部署目录副本
    nohup python3 "$REPO_FIXTURES_DIR/s2sql_mock.py" "$S2SQL_MOCK_PORT" \
      >"$RUN_LOG_DIR/s2sql_mock_$S2SQL_MOCK_PORT.log" 2>&1 &
    echo "s2sql_mock.py (golden replay) started on $S2SQL_MOCK_PORT"
  else
    echo "s2sql_mock.py already listening on $S2SQL_MOCK_PORT"
  fi
}

wait_mysql_ready() {
  # 条件等待（原固定 sleep 25）：容器就绪即走（mysqladmin ping），超时报因并指向容器日志
  local deadline=$(( $(date +%s) + MYSQL_READY_TIMEOUT_S ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    if docker exec supersonic-e2e-mysql mysqladmin ping -ue2e -pe2e_pass --silent >/dev/null 2>&1; then
      echo "supersonic-e2e-mysql ready"
      return 0
    fi
    sleep "$MYSQL_READY_POLL_INTERVAL_S"
  done
  echo "ERROR: supersonic-e2e-mysql ${MYSQL_READY_TIMEOUT_S}s 内未就绪（轮询 ${MYSQL_READY_POLL_INTERVAL_S}s）；" \
    "查容器日志：docker logs supersonic-e2e-mysql" >&2
  return 1
}

ensure_mysql() {
  if ! docker network inspect docker_supersonic_network >/dev/null 2>&1; then
    echo "WARN: docker network docker_supersonic_network 不存在，请确认实例 compose 网络名后再试" >&2
    exit 1
  fi
  if ! docker ps --format '{{.Names}}' | grep -qx 'supersonic-e2e-mysql'; then
    docker rm -f supersonic-e2e-mysql >/dev/null 2>&1 || true
    docker run -d --name supersonic-e2e-mysql --network docker_supersonic_network \
      --restart unless-stopped \
      -e MYSQL_ROOT_PASSWORD=e2e_root -e MYSQL_DATABASE=e2e_join \
      -e MYSQL_USER=e2e -e MYSQL_PASSWORD=e2e_pass mysql:8.0 >/dev/null
  fi
  wait_mysql_ready || exit 1
  docker exec supersonic-e2e-mysql mysql -ue2e -pe2e_pass e2e_join -e "
CREATE TABLE IF NOT EXISTS e2e_join_company (id int PRIMARY KEY, company_name varchar(64));
CREATE TABLE IF NOT EXISTS e2e_join_probe (id int AUTO_INCREMENT PRIMARY KEY, company_id int, probe_amount decimal(12,2), created_at date);
CREATE TABLE IF NOT EXISTS e2e_join_isolated (id int AUTO_INCREMENT PRIMARY KEY, note varchar(64));
CREATE TABLE IF NOT EXISTS e2e_artist (id int PRIMARY KEY, artist_name varchar(64), fan_count bigint, genre varchar(32));
INSERT INTO e2e_join_company SELECT * FROM (SELECT 1,'微软' UNION SELECT 2,'苹果' UNION SELECT 3,'谷歌') s
  WHERE NOT EXISTS (SELECT 1 FROM e2e_join_company);
INSERT INTO e2e_join_probe (company_id, probe_amount, created_at)
  SELECT * FROM (SELECT 1,1000,'2026-12-24' UNION SELECT 1,300,'2026-12-25' UNION SELECT 2,2000,'2026-12-24'
                 UNION SELECT 2,500,'2026-12-25' UNION SELECT 3,1500,'2026-12-25') s
  WHERE (SELECT COUNT(*) FROM e2e_join_probe) = 0;
INSERT INTO e2e_join_isolated (note)
  SELECT * FROM (SELECT '孤立数据一' UNION SELECT '孤立数据二') s
  WHERE (SELECT COUNT(*) FROM e2e_join_isolated) = 0;
INSERT INTO e2e_artist (id, artist_name, fan_count, genre)
  SELECT * FROM (SELECT 1,'周杰伦',80000000,'流行' UNION SELECT 2,'邓紫棋',45000000,'流行'
                 UNION SELECT 3,'凤凰传奇',60000000,'民族流行') s
  WHERE (SELECT COUNT(*) FROM e2e_artist) = 0;" >/dev/null 2>&1
  echo "supersonic-e2e-mysql ready (db e2e_join)"
}

build_fixtures() {
  (cd "$(dirname "$0")" && python3 fixtures/build_join_fixtures.py)
}

case "$ACTION" in
  mocks) start_mocks ;;
  mysql) ensure_mysql ;;
  fixtures) build_fixtures ;;
  all) start_mocks; ensure_mysql; build_fixtures ;;
  *) echo "usage: $0 {mocks|mysql|fixtures|all}" >&2; exit 2 ;;
esac
