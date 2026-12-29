-- PostgreSQL 存量库升级脚本（与 sql-update-mysql.sql 对应，PostgreSQL 方言）。
-- 适用场景：旧版本数据卷 + 新版本代码。全新部署（由 db/schema-postgres.sql 建库）无需执行。
-- 执行方式（只执行一次，语句均为幂等写法，重复执行安全）：
--   psql -h <host> -p <port> -U <user> -d <database> -f sql-update-postgres.sql
-- 执行前可用 scripts/pg-schema-check.sh 校验当前库与 schema-postgres.sql 的差异。

--20251221
ALTER TABLE s2_domain ADD COLUMN IF NOT EXISTS description varchar(500) DEFAULT NULL;

--20261222
-- s2_chat_parse：一个问题可有多行解析（parse_id 0..n，is_candidate 区分候选/选中），
-- commonIndex 必须是普通索引而不是唯一约束，否则 PG 上多候选解析必现 duplicate key（见 issue #24）。
ALTER TABLE s2_chat_parse DROP CONSTRAINT IF EXISTS commonindex;
DROP INDEX IF EXISTS commonindex;
CREATE INDEX IF NOT EXISTS commonindex ON s2_chat_parse (question_id);

--20261223
-- s2_chat_query：持久化解析终态与失败原因（issue #53）。
-- parse_state 取 ParseResp.ParseState 名称（PENDING 已创建未完成 / COMPLETED / FAILED），
-- parse_error_msg 仅 FAILED 时写入真实原因（如大模型调用超时），历史记录据此展示而不是误报"数据库繁忙"。
ALTER TABLE s2_chat_query ADD COLUMN IF NOT EXISTS parse_state varchar(20) DEFAULT NULL;
ALTER TABLE s2_chat_query ADD COLUMN IF NOT EXISTS parse_error_msg varchar(2000) DEFAULT NULL;

--20261226
-- 会话树（issue #75）：追加式节点树 + 会话树元数据。节点只追加不更新，
-- 变化 = 追加新节点 + 移动 s2_chat_tree.leaf_id；payload 存 jsonb。
CREATE TABLE IF NOT EXISTS s2_chat_node (
    id varchar(40) NOT NULL,
    chat_id bigint NOT NULL,
    run_id varchar(64) DEFAULT NULL,
    parent_id varchar(40) DEFAULT NULL,
    seq bigint NOT NULL,
    type varchar(32) NOT NULL,
    payload jsonb NOT NULL,
    created_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by varchar(64) DEFAULT NULL,
    CONSTRAINT pk_s2_chat_node PRIMARY KEY (id),
    CONSTRAINT uk_s2_chat_node_chat_seq UNIQUE (chat_id, seq)
);
CREATE INDEX IF NOT EXISTS idx_node_chat_seq ON s2_chat_node (chat_id, seq);
CREATE INDEX IF NOT EXISTS idx_node_parent ON s2_chat_node (parent_id);
CREATE INDEX IF NOT EXISTS idx_node_run ON s2_chat_node (run_id);

CREATE TABLE IF NOT EXISTS s2_chat_tree (
    chat_id bigint NOT NULL,
    agent_id bigint DEFAULT NULL,
    leaf_id varchar(40) DEFAULT NULL,
    node_count bigint NOT NULL DEFAULT 0,
    updated_at timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_s2_chat_tree PRIMARY KEY (chat_id)
);

--20261229
-- s2_chat_parse.query_text：varchar(500) → text（parse 结果持久化溢出修复）。
-- 多轮改写 / LLM 长输出会把改写后的长问题文本写入 parse 行
-- （NL2SQLParser.rewriteMultiTurn 将 rewrite 结果回写 request.queryText，
-- 经 ChatQueryRepositoryImpl → ChatParseMapper.batchSaveParseInfo 落库），
-- 超过 500 字符即触发 value too long for type character varying(500)，
-- 该轮 parse.state=FAILED。加宽为 text 与 s2_chat_query.query_text（text）一致；
-- 加宽只增不减，历史数据不受影响；重复执行安全（PG varchar→text 加宽幂等）。
ALTER TABLE s2_chat_parse ALTER COLUMN query_text TYPE text;
