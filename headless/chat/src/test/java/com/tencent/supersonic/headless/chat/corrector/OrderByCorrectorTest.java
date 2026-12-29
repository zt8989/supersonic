package com.tencent.supersonic.headless.chat.corrector;

import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SqlInfo;
import com.tencent.supersonic.headless.chat.ChatQueryContext;
import org.junit.Assert;
import org.junit.jupiter.api.Test;

/**
 * Acceptance item 23 (chatbi Q2): LLM-generated S2SQL may append {@code ORDER BY id} (the primary
 * key surfaced as PrimaryKeyField in the prompt schema) on aggregate queries, which strict engines
 * such as PostgreSQL reject because id is not in the GROUP BY clause.
 *
 * <p>
 * Reproduction: the aggregate Q2 SQL shape recorded in the acceptance report ("最近7天每天有多少会话？"
 * METRIC_ORDERBY variant) passed through the pipeline unchanged before the fix.
 * {@link OrderByCorrector} must strip the invalid ORDER BY while keeping valid orderings.
 */
class OrderByCorrectorTest {

    @Test
    void testRemovePrimaryKeyOrderByFromAggregateSql() {
        // acceptance Q2 shape: aggregate with GROUP BY 数据日期 + invalid ORDER BY id
        String sql = "SELECT 数据日期, COUNT(DISTINCT user_name) AS 会话数 FROM 会话表 "
                + "WHERE 数据日期 >= '2026-12-18' AND 数据日期 < '2026-12-25' "
                + "GROUP BY 数据日期 ORDER BY id LIMIT 31";
        SemanticParseInfo parseInfo = buildParseInfo(sql);

        new OrderByCorrector().correct(buildQueryContext(), parseInfo);

        Assert.assertEquals("SELECT 数据日期, COUNT(DISTINCT user_name) AS 会话数 FROM 会话表 "
                + "WHERE 数据日期 >= '2026-12-18' AND 数据日期 < '2026-12-25' " + "GROUP BY 数据日期 LIMIT 31",
                parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void testRemoveOrderByWhenAggregateWithoutGroupBy() {
        // SELECT COUNT(...) with ORDER BY on a bare column is invalid as well
        String sql = "SELECT COUNT(user_name) AS 消息数 FROM 会话表 WHERE 数据日期 >= '2026-12-18' "
                + "ORDER BY id LIMIT 1";
        SemanticParseInfo parseInfo = buildParseInfo(sql);

        new OrderByCorrector().correct(buildQueryContext(), parseInfo);

        Assert.assertEquals(
                "SELECT COUNT(user_name) AS 消息数 FROM 会话表 WHERE 数据日期 >= '2026-12-18' LIMIT 1",
                parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void testMixedOrderByOnlyInvalidFieldRemoved() {
        String sql = "SELECT 数据日期, COUNT(id) FROM 会话表 GROUP BY 数据日期 ORDER BY id, 数据日期 DESC";
        SemanticParseInfo parseInfo = buildParseInfo(sql);

        new OrderByCorrector().correct(buildQueryContext(), parseInfo);

        Assert.assertEquals("SELECT 数据日期, COUNT(id) FROM 会话表 GROUP BY 数据日期 ORDER BY 数据日期 DESC",
                parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void testKeepOrderByOnGroupedColumn() {
        String sql = "SELECT 数据日期, COUNT(id) FROM 会话表 GROUP BY 数据日期 ORDER BY 数据日期 DESC";
        SemanticParseInfo parseInfo = buildParseInfo(sql);

        new OrderByCorrector().correct(buildQueryContext(), parseInfo);

        Assert.assertEquals(sql, parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void testKeepOrderByOnAggregateFunctionAndAlias() {
        String sql = "SELECT 部门, SUM(访问次数) AS 访问次数 FROM 超音数 GROUP BY 部门 "
                + "ORDER BY SUM(访问次数) DESC, 访问次数";
        SemanticParseInfo parseInfo = buildParseInfo(sql);

        new OrderByCorrector().correct(buildQueryContext(), parseInfo);

        Assert.assertEquals(sql, parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void testDetailQueryUntouched() {
        // detail queries have no aggregate shape: ORDER BY on any column is legal
        String sql = "SELECT user_name, id FROM 会话表 WHERE 数据日期 >= '2026-12-18' ORDER BY id";
        SemanticParseInfo parseInfo = buildParseInfo(sql);

        new OrderByCorrector().correct(buildQueryContext(), parseInfo);

        Assert.assertEquals(sql, parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    @Test
    void testComplexSqlUntouched() {
        String sql = "WITH t AS (SELECT 数据日期, COUNT(id) AS c FROM 会话表 GROUP BY 数据日期) "
                + "SELECT 数据日期, c FROM t ORDER BY id";
        SemanticParseInfo parseInfo = buildParseInfo(sql);

        new OrderByCorrector().correct(buildQueryContext(), parseInfo);

        Assert.assertEquals(sql, parseInfo.getSqlInfo().getCorrectedS2SQL());
    }

    private SemanticParseInfo buildParseInfo(String sql) {
        SemanticParseInfo semanticParseInfo = new SemanticParseInfo();
        SqlInfo sqlInfo = new SqlInfo();
        sqlInfo.setParsedS2SQL(sql);
        sqlInfo.setCorrectedS2SQL(sql);
        semanticParseInfo.setSqlInfo(sqlInfo);
        return semanticParseInfo;
    }

    private ChatQueryContext buildQueryContext() {
        // OrderByCorrector works purely on the SQL shape and needs no schema mapping
        return new ChatQueryContext();
    }
}
