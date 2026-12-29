package com.tencent.supersonic.common.calcite;

import com.tencent.supersonic.common.jsqlparser.OracleSqlRewriteUtil;
import com.tencent.supersonic.common.pojo.enums.EngineType;
import org.apache.calcite.sql.SqlBasicCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.pretty.SqlPrettyWriter;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlDialectFactoryTest {

    private String toSql(EngineType engineType, String sql) throws Exception {
        SqlParser.Config parserConfig = Configuration.getParserConfig(engineType);
        SqlNode sqlNode = SqlParser.create(sql, parserConfig).parseQuery();
        SqlPrettyWriter writer = new SqlPrettyWriter(Configuration.getSqlWriterConfig(engineType));
        writer.setNeedWhitespace(false);
        sqlNode.unparse(writer, 0, 0);
        return writer.toString();
    }

    @Test
    void oracleDialectShouldBeSemanticOracleDialect() {
        assertTrue(SqlDialectFactory
                .getSqlDialect(EngineType.ORACLE) instanceof SemanticOracleDialect);
    }

    @Test
    void oracleJoinModelSqlFromOwnerCaseMustRenderWithoutTableAliasAs() throws Exception {
        // owner 2026-12-28 真实案例（进件数据助理）：进件数据集 join 模型，最终执行 SQL 在 Oracle
        // 报 ORA-00907 缺失右括号，根因即 FROM (SELECT * FROM ...) AS t2/t3 的表别名 AS。
        // 用 owner 实际最终 SQL（已含 ROWNUM 行数包装）做方言往返，不得再出现表别名 AS。
        String ownerSql =
                "WITH t_5 AS (SELECT t3.AMOUNT, t2.HX_ORG_CUS_ID, t2.CREATE_TIME, t2.UPDATE_TIME, "
                        + "t3.TASK_ID FROM (SELECT * FROM MWEIS.MWEIS_CREDIT_APPLY) AS t2 "
                        + "LEFT JOIN (SELECT * FROM MWEIS.MWEIS_LOAN_APPLY) AS t3 "
                        + "ON t2.HX_ORG_CUS_ID = t3.HX_ORG_CUS_ID) "
                        + "SELECT * FROM (SELECT TO_CHAR(TRUNC(UPDATE_TIME, 'DD'), 'YYYY-MM-DD'), "
                        + "TO_CHAR(TRUNC(CREATE_TIME, 'DD'), 'YYYY-MM-DD'), "
                        + "COUNT(TASK_ID) AS credit_apply_cnt, COUNT(TASK_ID) AS loan_apply_cnt, "
                        + "SUM(AMOUNT) AS loan_apply_amount, "
                        + "count(DISTINCT HX_ORG_CUS_ID) AS credit_apply_cust_cnt FROM t_5 "
                        + "WHERE CREATE_TIME >= TO_DATE('2026-12-01', 'YYYY-MM-DD') "
                        + "AND CREATE_TIME < TO_DATE('2026-12-02', 'YYYY-MM-DD') "
                        + "GROUP BY TO_CHAR(TRUNC(UPDATE_TIME, 'DD'), 'YYYY-MM-DD'), "
                        + "TO_CHAR(TRUNC(CREATE_TIME, 'DD'), 'YYYY-MM-DD')) WHERE ROWNUM <= 200";
        String rendered = toSql(EngineType.ORACLE, ownerSql);
        String normalized = rendered.replaceAll("\\s+", " ").toUpperCase();
        // WITH 的 AS（SqlWithItem 固定输出）合法且必需，保留；派生表别名 AS 必须消失
        assertTrue(normalized.contains("WITH T_5 AS"), rendered);
        assertFalse(normalized.contains("MWEIS_CREDIT_APPLY) AS T2"), rendered);
        assertFalse(normalized.contains("MWEIS_LOAN_APPLY) AS T3"), rendered);
        assertTrue(normalized.contains("MWEIS_CREDIT_APPLY) T2"), rendered);
        assertTrue(normalized.contains("MWEIS_LOAN_APPLY) T3"), rendered);
    }

    @Test
    void oracleGeneratedSqlShouldNotContainBacktickOrLimit() throws Exception {
        String sql = toSql(EngineType.ORACLE,
                "SELECT field_a, COUNT(1) AS impressions FROM t_1 WHERE field_a = 'x' "
                        + "GROUP BY field_a ORDER BY impressions DESC LIMIT 10");
        assertFalse(sql.contains("`"), "Oracle SQL must not contain backticks: " + sql);
        // the dialect layer emits the LIMIT form (older Oracle releases have no ANSI OFFSET/FETCH);
        // after the Oracle row-cap rewrite the SQL must use ROWNUM only
        String rewritten = OracleSqlRewriteUtil.rewriteRowLimit(sql, 0);
        String upper = rewritten.toUpperCase();
        assertFalse(upper.contains("LIMIT"), rewritten);
        assertFalse(upper.contains("FETCH"), rewritten);
        assertFalse(upper.contains("OFFSET"), rewritten);
        assertTrue(upper.contains("ROWNUM <= 10"), rewritten);
    }

    @Test
    void oracleGeneratedSqlShouldKeepPlainIdentifiersUnquoted() throws Exception {
        String sql = toSql(EngineType.ORACLE, "SELECT field_a, COUNT(1) FROM t_1 GROUP BY field_a");
        assertTrue(sql.contains("SELECT field_a, COUNT(1)"), sql);
        assertTrue(sql.contains("t_1"), sql);
    }

    @Test
    void oracleDerivedTableAliasMustNotUseAs() throws Exception {
        // Oracle 不接受派生表/表别名的 AS：FROM (SELECT ...) AS t2 报 ORA-00907（缺失右括号），
        // 见 owner 进件数据集 join 模型样本；SqlAsOperator 按 dialect.allowsAs() 决定是否输出 AS，
        // 因此 Oracle 方言必须返回 false，把 AS t2 渲染成 t2
        assertFalse(((SemanticOracleDialect) SqlDialectFactory.getSqlDialect(EngineType.ORACLE))
                .allowsAs(), "Oracle dialect must not allow AS for table aliases");
        // owner 场景同构：join 模型派生表 AS 别名 + LEFT JOIN；Oracle 不接受表别名 AS（ORA-00907）
        String sql = toSql(EngineType.ORACLE,
                "SELECT t2.field_a, t3.field_b FROM (SELECT * FROM db_a.model_a) AS t2 "
                        + "LEFT JOIN (SELECT * FROM db_b.model_b) AS t3 ON t2.id = t3.id");
        String normalized = sql.replaceAll("\\s+", " ");
        assertFalse(sql.toUpperCase().contains(" AS "), "derived table alias must not use AS: " + sql);
        assertTrue(normalized.contains("FROM (SELECT * FROM db_a.model_a) t2"), sql);
        assertTrue(normalized.contains("LEFT JOIN (SELECT * FROM db_b.model_b) t3"), sql);
        // 列别名不受影响（Oracle 接受无 AS 的列别名）
        String columnAliasSql = toSql(EngineType.ORACLE,
                "SELECT field_a AS alias_a FROM t_1");
        assertFalse(columnAliasSql.toUpperCase().contains(" AS "), columnAliasSql);
        assertTrue(columnAliasSql.contains("alias_a"), columnAliasSql);
        // WITH 子句仍保留 AS（SqlWithItem 固定输出 AS，Oracle WITH 语法要求 AS）
        String withSql = toSql(EngineType.ORACLE,
                "WITH t_5 AS (SELECT field_a FROM (SELECT * FROM t_1) t2) SELECT field_a FROM t_5");
        assertTrue(withSql.replaceAll("\\s+", " ").toUpperCase().contains("WITH T_5 AS"), withSql);
        assertFalse(withSql.toUpperCase().contains(") AS T2"), withSql);
        // 生成 SQL 仍可被 JSqlParser 解析（Oracle 行数改写链路依赖重新解析），且改写后仍无 AS 表别名
        String rewritten = OracleSqlRewriteUtil.rewriteRowLimit(sql, 200);
        assertFalse(rewritten.toUpperCase().contains("LIMIT"), rewritten);
        assertTrue(rewritten.toUpperCase().contains("ROWNUM"), rewritten);
    }

    @Test
    void oracleGeneratedSqlShouldNotContainBacktick() throws Exception {
        String sql = toSql(EngineType.ORACLE, "SELECT field_a FROM t_1 WHERE field_a = 'x'");
        assertFalse(sql.contains("`"), sql);
    }

    private String unparseNode(EngineType engineType, SqlNode node) {
        SqlPrettyWriter writer = new SqlPrettyWriter(Configuration.getSqlWriterConfig(engineType));
        writer.setNeedWhitespace(false);
        node.unparse(writer, 0, 0);
        return writer.toString();
    }

    private String renderIdentifier(EngineType engineType, String name) {
        SqlPrettyWriter writer = new SqlPrettyWriter(Configuration.getSqlWriterConfig(engineType));
        writer.setNeedWhitespace(false);
        writer.identifier(name, false);
        return writer.toString();
    }

    private String renderAlias(EngineType engineType, String alias) {
        SqlParserPos pos = SqlParserPos.ZERO;
        SqlBasicCall aliased = new SqlBasicCall(
                SqlStdOperatorTable.AS, new java.util.ArrayList<>(java.util.Arrays
                        .asList(new SqlIdentifier("field_a", pos), new SqlIdentifier(alias, pos))),
                pos, null);
        return unparseNode(engineType, aliased);
    }

    @Test
    void oracleShouldQuoteReservedWordIdentifiersWithDoubleQuote() {
        assertEquals("\"order\"", renderIdentifier(EngineType.ORACLE, "order"));
        assertEquals("\"level\"", renderIdentifier(EngineType.ORACLE, "level"));
    }

    @Test
    void oracleShouldKeepPlainIdentifiersUnquoted() {
        assertEquals("field_a", renderIdentifier(EngineType.ORACLE, "field_a"));
        assertEquals("t_1", renderIdentifier(EngineType.ORACLE, "t_1"));
    }

    @Test
    void mysqlShouldQuoteReservedWordIdentifiersWithBacktick() {
        assertEquals("`order`", renderIdentifier(EngineType.MYSQL, "order"));
        assertEquals("`key`", renderIdentifier(EngineType.MYSQL, "key"));
        assertEquals("field_a", renderIdentifier(EngineType.MYSQL, "field_a"));
    }

    @Test
    void oracleShouldQuoteReservedWordAlias() {
        assertTrue(renderAlias(EngineType.ORACLE, "level").contains("\"level\""),
                renderAlias(EngineType.ORACLE, "level"));
        assertFalse(renderAlias(EngineType.ORACLE, "level").contains("`"),
                renderAlias(EngineType.ORACLE, "level"));
    }

    @Test
    void mysqlShouldQuoteReservedWordAlias() {
        assertTrue(renderAlias(EngineType.MYSQL, "key").contains("`key`"),
                renderAlias(EngineType.MYSQL, "key"));
    }
}
