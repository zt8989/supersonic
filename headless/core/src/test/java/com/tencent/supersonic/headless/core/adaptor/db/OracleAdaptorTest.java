package com.tencent.supersonic.headless.core.adaptor.db;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OracleAdaptorTest {

    private final OracleAdaptor adaptor = new OracleAdaptor();

    @Test
    void rewriteSqlShouldReplaceBackticksWithDoubleQuotes() {
        String sql = "SELECT `field_a`, COUNT(1) FROM `t_1` GROUP BY `field_a`";
        assertEquals("SELECT \"field_a\", COUNT(1) FROM \"t_1\" GROUP BY \"field_a\"",
                adaptor.rewriteSql(sql));
    }

    @Test
    void rewriteSqlShouldLeaveDoubleQuotedSqlUnchanged() {
        String sql = "SELECT \"field_a\" FROM t_1";
        assertEquals(sql, adaptor.rewriteSql(sql));
    }

    @Test
    void rewriteSqlShouldConvertTopLevelLimitToRownum() {
        String sql = "SELECT field_a FROM t_1 WHERE field_a = 'x' LIMIT 1000";
        String rewritten = adaptor.rewriteSql(sql);
        String upper = rewritten.toUpperCase();
        assertFalse(upper.contains("LIMIT"), rewritten);
        assertFalse(upper.contains("FETCH"), rewritten);
        assertFalse(upper.contains("OFFSET"), rewritten);
        assertTrue(upper.contains("ROWNUM <= 1000"), rewritten);
        assertTrue(rewritten.contains("WHERE field_a = 'x'"), rewritten);
    }

    @Test
    void rewriteSqlShouldKeepOrderingInsideRownumSubquery() {
        String rewritten =
                adaptor.rewriteSql("SELECT field_a FROM t_1 ORDER BY field_a DESC LIMIT 10");
        String upper = rewritten.toUpperCase();
        assertFalse(upper.contains("LIMIT"), rewritten);
        assertTrue(rewritten.contains("ORDER BY field_a DESC"), rewritten);
        assertTrue(upper.contains("ROWNUM <= 10"), rewritten);
    }

    @Test
    void rewriteSqlShouldConvertLimitWithOffsetToRowNumber() {
        String rewritten = adaptor.rewriteSql("SELECT field_a FROM t_1 LIMIT 10 OFFSET 5");
        String upper = rewritten.toUpperCase();
        assertFalse(upper.contains("LIMIT"), rewritten);
        assertFalse(upper.contains("OFFSET"), rewritten);
        assertTrue(upper.contains("ROW_NUMBER()"), rewritten);
        assertTrue(upper.contains("RN > 5"), rewritten);
        assertTrue(upper.contains("RN <= 15"), rewritten);
    }

    @Test
    void rewriteSqlShouldConvertAnsiFetchFirstToRownum() {
        String rewritten = adaptor
                .rewriteSql("SELECT field_a FROM t_1 OFFSET 0 ROWS FETCH FIRST 1000 ROWS ONLY");
        String upper = rewritten.toUpperCase();
        assertFalse(upper.contains("FETCH"), rewritten);
        assertFalse(upper.contains("OFFSET"), rewritten);
        assertTrue(upper.contains("ROWNUM <= 1000"), rewritten);
    }

    @Test
    void rewriteSqlShouldHandleWithQueries() {
        String sql = "WITH t AS (SELECT field_a FROM t_1) SELECT field_a FROM t LIMIT 1000";
        String rewritten = adaptor.rewriteSql(sql);
        String upper = rewritten.toUpperCase();
        assertTrue(upper.contains("WITH"), rewritten);
        assertFalse(upper.contains("LIMIT"), rewritten);
        assertFalse(upper.contains("FETCH"), rewritten);
        assertTrue(upper.contains("ROWNUM <= 1000"), rewritten);
    }

    @Test
    void rewriteSqlShouldLeaveSqlWithoutLimitUnchanged() {
        String sql = "SELECT field_a FROM t_1 WHERE field_a = 'x'";
        assertEquals(sql, adaptor.rewriteSql(sql));
    }

    /** date literals: string vs date column comparisons must become explicit TO_DATE calls. */
    @Test
    void rewriteSqlShouldRewriteDateStringComparisonsToToDate() {
        String rewritten =
                adaptor.rewriteSql("WITH t_5 AS (SELECT CREATE_TIME FROM MWEIS.MWEIS_CREDIT_APPLY) "
                        + "SELECT COUNT(1) FROM t_5 "
                        + "WHERE CREATE_TIME >= '2026-12-01' AND CREATE_TIME <= '2026-12-24'");
        String upper = rewritten.toUpperCase();
        assertTrue(upper.contains("TO_DATE('2026-12-01', 'YYYY-MM-DD')"), rewritten);
        assertTrue(upper.contains("TO_DATE('2026-12-24', 'YYYY-MM-DD')"), rewritten);
        assertFalse(rewritten.contains(">= '2026-12-01'"), rewritten);
    }

    /** the owner-reported query: date literals + ANSI FETCH FIRST, both fixed in one pass. */
    @Test
    void rewriteSqlShouldFixDateLiteralsAndFetchFirstTogether() {
        String rewritten =
                adaptor.rewriteSql("WITH t_5 AS (SELECT CREATE_TIME FROM MWEIS.MWEIS_CREDIT_APPLY) "
                        + "SELECT COUNT(1) FROM t_5 "
                        + "WHERE CREATE_TIME >= '2026-12-01' AND CREATE_TIME <= '2026-12-24' "
                        + "FETCH FIRST 1000 ROWS ONLY");
        String upper = rewritten.toUpperCase();
        assertFalse(upper.contains("FETCH"), rewritten);
        assertFalse(upper.contains("OFFSET"), rewritten);
        assertTrue(upper.contains("ROWNUM <= 1000"), rewritten);
        assertTrue(upper.contains("TO_DATE('2026-12-01', 'YYYY-MM-DD')"), rewritten);
        assertTrue(upper.contains("TO_DATE('2026-12-24', 'YYYY-MM-DD')"), rewritten);
    }

    @Test
    void rewriteSqlShouldRewriteDateTimeStringsToToTimestamp() {
        String rewritten = adaptor
                .rewriteSql("SELECT COUNT(1) FROM t_1 WHERE CREATE_TIME >= '2026-12-01 10:30:00'");
        String upper = rewritten.toUpperCase();
        assertTrue(upper.contains("TO_TIMESTAMP"), rewritten);
        assertFalse(rewritten.contains(">= '2026-12-01 10:30:00'"), rewritten);
    }

    @Test
    void rewriteSqlShouldKeepNonDateStringComparisons() {
        String sql = "SELECT field_a FROM t_1 WHERE name = 'hello' AND status >= 'A'";
        assertEquals(sql, adaptor.rewriteSql(sql));
    }

    /** chain 1: DatabaseServiceImpl.executeSql(SqlExecuteReq) wraps the raw SQL with a cap. */
    @Test
    void wrapLimitShouldCapArbitrarySqlWithRownum() {
        assertEquals("SELECT * FROM (SELECT field_a FROM t_1) WHERE ROWNUM <= 1000",
                adaptor.wrapLimit("SELECT field_a FROM t_1", 1000));
        // a top-level LIMIT already present in the wrapped SQL is stripped and merged
        assertEquals("SELECT * FROM (SELECT field_a FROM t_1) WHERE ROWNUM <= 500",
                adaptor.wrapLimit("SELECT field_a FROM t_1 LIMIT 500", 1000));
        // the injected cap wins over a larger inner LIMIT
        assertEquals("SELECT * FROM (SELECT field_a FROM t_1) WHERE ROWNUM <= 1000",
                adaptor.wrapLimit("SELECT field_a FROM t_1 LIMIT 5000", 1000));
        // the SQL inside the wrapper carries backticks generated elsewhere
        assertEquals("SELECT * FROM (SELECT \"field_a\" FROM \"t_1\") WHERE ROWNUM <= 1000",
                adaptor.wrapLimit("SELECT `field_a` FROM `t_1`", 1000));
    }

    /** chain 2: DatabaseServiceImpl.getColumns(id, sql) wraps with a row cap of 1. */
    @Test
    void wrapLimitShouldCapToOneRowForColumnPreview() {
        assertEquals("SELECT * FROM (SELECT field_a FROM t_1) WHERE ROWNUM <= 1",
                adaptor.wrapLimit("SELECT field_a FROM t_1", 1));
    }

    /** chain 3: ResultLimitOptimizer appends the cap to a SQL without top-level LIMIT. */
    @Test
    void appendLimitShouldAppendRownumCap() {
        assertEquals(
                "SELECT * FROM (SELECT field_a, COUNT(1) FROM t_1 GROUP BY field_a "
                        + "ORDER BY field_a DESC) WHERE ROWNUM <= 1000",
                adaptor.appendLimit("SELECT field_a, COUNT(1) FROM t_1 GROUP BY field_a "
                        + "ORDER BY field_a DESC", 1000));
        // WITH 子句必须提升到语句顶层（Oracle 不允许 WITH 出现在子查询里，ORA-32034），
        // 包裹只作用于 WITH 之后的主体 SELECT
        assertEquals(
                "WITH t AS (SELECT field_a FROM t_1) "
                        + "SELECT * FROM (SELECT field_a FROM t) WHERE ROWNUM <= 1000",
                adaptor.appendLimit("WITH t AS (SELECT field_a FROM t_1) SELECT field_a FROM t",
                        1000));
    }

    /** PR #67 regression: LIMIT 100 stays LIMIT 100 semantics via ROWNUM, never FETCH FIRST. */
    @Test
    void appendLimitShouldKeepExistingSmallerLimitAsRownum() {
        String rewritten = adaptor
                .appendLimit("SELECT field_a FROM t_1 ORDER BY field_a DESC LIMIT 100", 1000);
        String upper = rewritten.toUpperCase();
        assertFalse(upper.contains("LIMIT"), rewritten);
        assertFalse(upper.contains("FETCH"), rewritten);
        assertFalse(upper.contains("OFFSET"), rewritten);
        assertTrue(upper.contains("ROWNUM <= 100"), rewritten);
    }

    @Test
    void wrapLimitShouldNotDoubleWrapExistingRownum() {
        String sql = "SELECT * FROM (SELECT field_a FROM t_1) WHERE ROWNUM <= 500";
        assertEquals(sql, adaptor.wrapLimit(sql, 1000));
    }

    @Test
    void wrapLimitShouldFallBackToRawSqlWhenUnparsable() {
        String sql = "not a valid sql statement !!!";
        assertEquals(sql, adaptor.wrapLimit(sql, 1000));
    }

    @Test
    void wrapLimitShouldReturnRawSqlForNonPositiveCap() {
        String sql = "SELECT field_a FROM t_1";
        assertEquals(sql, adaptor.wrapLimit(sql, 0));
    }

    /**
     * Issue: date range on a datetime column. The inclusive day upper bound must become a
     * left-closed right-open range so rows on the end day keep their time-of-day.
     */
    @Test
    void rewriteSqlShouldMakeDayRangeRightOpen() {
        String rewritten = adaptor.rewriteSql(
                "SELECT CREATE_TIME, COUNT(1) FROM t_1 WHERE CREATE_TIME >= '2026-12-01' "
                        + "AND CREATE_TIME <= '2026-12-07' GROUP BY CREATE_TIME");
        String upper = rewritten.toUpperCase();
        assertTrue(upper.contains("CREATE_TIME >= TO_DATE('2026-12-01', 'YYYY-MM-DD')"), rewritten);
        assertTrue(upper.contains("CREATE_TIME < TO_DATE('2026-12-07', 'YYYY-MM-DD') + 1"),
                rewritten);
        assertFalse(upper.contains("<="), rewritten);
    }

    /**
     * Item 44: LLM 生成的 S2SQL 别名可能自带一层双引号（如 AS "_探测金额_"）。归一化为反引号别名后， Oracle 方言适配（反引号→双引号）不得产出双层引号（AS
     * ""_探测金额_""），否则 JSqlParser 解析失败。
     */
    @Test
    void rewriteSqlShouldNotDoubleQuoteAliasAlreadyQuotedByLlm() {
        String s2sql = "SELECT 部门, SUM(访问次数) AS \"_探测金额_\" FROM 超音数 "
                + "WHERE datediff('day', 数据日期, '2026-12-29') <= 3 "
                + "GROUP BY 部门 ORDER BY \"_探测金额_\" DESC LIMIT 10";
        String backticked = com.tencent.supersonic.common.jsqlparser.SqlReplaceHelper
                .replaceAliasWithBackticks(s2sql);
        assertFalse(backticked.contains("\"\""), "归一化后别名不应嵌套引号: " + backticked);

        String rewritten = adaptor.rewriteSql(backticked);
        assertFalse(rewritten.contains("\"\""), "Oracle 方言下不应出现双层引号别名: " + rewritten);
        assertTrue(rewritten.contains("AS \"_探测金额_\""), "应保留单层双引号别名: " + rewritten);

        // 反引号+双引号嵌套输入（LLM 直接回显 `` `\"_探测金额_\"` ``）同样归一化
        String nestedS2sql = "SELECT 部门, SUM(访问次数) AS `\"_探测金额_\"` FROM 超音数 "
                + "WHERE datediff('day', 数据日期, '2026-12-29') <= 3 GROUP BY 部门";
        String rewrittenNested =
                adaptor.rewriteSql(com.tencent.supersonic.common.jsqlparser.SqlReplaceHelper
                        .replaceAliasWithBackticks(nestedS2sql));
        assertFalse(rewrittenNested.contains("\"\""), "不应出现双层引号别名: " + rewrittenNested);
        assertTrue(rewrittenNested.contains("AS \"_探测金额_\""), "应保留单层双引号别名: " + rewrittenNested);
    }
}
