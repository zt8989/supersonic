package com.tencent.supersonic.headless.server.utils;

import com.tencent.supersonic.common.jsqlparser.SqlSelectHelper;
import com.tencent.supersonic.common.pojo.Aggregator;
import com.tencent.supersonic.common.pojo.DateConf;
import com.tencent.supersonic.common.pojo.DateConf.DateMode;
import com.tencent.supersonic.common.pojo.enums.AggOperatorEnum;
import com.tencent.supersonic.common.pojo.enums.QueryType;
import com.tencent.supersonic.common.util.ContextUtils;
import com.tencent.supersonic.common.util.DateModeUtils;
import com.tencent.supersonic.common.util.SqlFilterUtils;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.request.QuerySqlReq;
import com.tencent.supersonic.headless.api.pojo.request.QueryStructReq;
import com.tencent.supersonic.headless.chat.utils.QueryReqBuilder;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.SelectItem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the rule-based query path (QueryStructReq -> S2SQL) always produces legal SQL for
 * metrics with COUNT(DISTINCT x), SUM(x) and count-of-records style aggregations.
 */
class QueryStructReqBuildSqlTest {

    private MockedStatic<ContextUtils> mockContextUtils;

    @AfterEach
    void close() {
        if (mockContextUtils != null) {
            mockContextUtils.close();
        }
    }

    @BeforeEach
    void init() {
        mockContextUtils = Mockito.mockStatic(ContextUtils.class);
        mockContextUtils.when(() -> ContextUtils.getBean(SqlFilterUtils.class))
                .thenReturn(new SqlFilterUtils());
        mockContextUtils.when(() -> ContextUtils.getBean(DateModeUtils.class))
                .thenReturn(new DateModeUtils());
    }

    private DateConf dateConf() {
        DateConf dateConf = new DateConf();
        dateConf.setDateMode(DateMode.LIST);
        dateConf.setDateField("CREATE_TIME");
        dateConf.setDateList(List.of("2024-01-01"));
        return dateConf;
    }

    private QueryStructReq structReq(List<String> groups, Aggregator... aggregators) {
        QueryStructReq queryStructReq = new QueryStructReq();
        queryStructReq.setDataSetId(5L);
        queryStructReq.setDataSetName("进件数据集");
        queryStructReq.setQueryType(QueryType.AGGREGATE);
        queryStructReq.setDateInfo(dateConf());
        queryStructReq.setGroups(groups);
        queryStructReq.setAggregators(Arrays.asList(aggregators));
        queryStructReq.setLimit(200);
        queryStructReq.setOffset(0);
        return queryStructReq;
    }

    private boolean containsIgnoreCase(String sql, String expected) {
        return sql.toUpperCase().contains(expected.toUpperCase());
    }

    private PlainSelect parseToPlainSelect(String sql) throws Exception {
        net.sf.jsqlparser.statement.Statement statement = CCJSqlParserUtil.parse(sql);
        assertTrue(statement instanceof PlainSelect, sql);
        return (PlainSelect) statement;
    }

    /** Case 1: metric expr is COUNT(DISTINCT field). */
    @Test
    void countDistinctMetricProducesParsableSql() throws Exception {
        QuerySqlReq req = structReq(Collections.emptyList(),
                new Aggregator("授信进件客户数", AggOperatorEnum.COUNT_DISTINCT)).convert();
        String sql = req.getSql();
        assertNotNull(sql);
        assertTrue(containsIgnoreCase(sql, "COUNT(DISTINCT 授信进件客户数)"), sql);
        parseToPlainSelect(sql);
    }

    /** Case 2: metric expr is SUM(field). */
    @Test
    void sumMetricProducesParsableSql() throws Exception {
        QuerySqlReq req =
                structReq(Collections.emptyList(), new Aggregator("授信申请金额", AggOperatorEnum.SUM))
                        .convert();
        String sql = req.getSql();
        assertNotNull(sql);
        assertTrue(sql.contains("SUM(授信申请金额)"), sql);
        parseToPlainSelect(sql);
    }

    /**
     * Case 3: count-of-records metric with no aggregation function (blank default agg maps to
     * AggOperatorEnum.NONE). Must not emit a bare "(记录数)" column.
     */
    @Test
    void noneAggMetricProducesCountOne() throws Exception {
        QuerySqlReq req =
                structReq(Collections.emptyList(), new Aggregator("记录数", AggOperatorEnum.NONE))
                        .convert();
        String sql = req.getSql();
        assertNotNull(sql);
        assertTrue(sql.contains("COUNT(1)"), sql);
        parseToPlainSelect(sql);
    }

    /**
     * Case 4: defaultAgg stored as plain "DISTINCT" (count-distinct style measure). Must not emit
     * DISTINCT(field) as a function.
     */
    @Test
    void distinctAggMetricProducesCountDistinct() throws Exception {
        QuerySqlReq req = structReq(Collections.emptyList(),
                new Aggregator("授信客户数", AggOperatorEnum.DISTINCT)).convert();
        String sql = req.getSql();
        assertNotNull(sql);
        assertTrue(containsIgnoreCase(sql, "COUNT(DISTINCT 授信客户数)"), sql);
        parseToPlainSelect(sql);
    }

    /**
     * Case 5 (production shape): several metrics of all forms above grouped by a time dimension
     * with LIMIT/OFFSET, exactly the rule-query path used in the incident.
     */
    @Test
    void multiMetricGroupByLimitOffsetIsParsable() throws Exception {
        QueryStructReq structReq =
                structReq(List.of("CREATE_TIME"), new Aggregator("授信申请数", AggOperatorEnum.COUNT),
                        new Aggregator("授信进件客户数", AggOperatorEnum.COUNT_DISTINCT),
                        new Aggregator("记录数", AggOperatorEnum.NONE),
                        new Aggregator("授信申请金额", AggOperatorEnum.SUM),
                        new Aggregator("授信客户数", AggOperatorEnum.DISTINCT));
        QuerySqlReq req = structReq.convert();
        String sql = req.getSql();
        assertNotNull(sql);

        PlainSelect plainSelect = parseToPlainSelect(sql);
        assertEquals(6, plainSelect.getSelectItems().size());
        assertEquals(1,
                plainSelect.getGroupBy().getGroupByExpressionList().getExpressions().size());
        assertEquals(new LongValue(200), plainSelect.getLimit().getRowCount());
        assertEquals(new LongValue(0), plainSelect.getOffset().getOffset());

        String noTables = sql.substring(sql.indexOf(' ') + 1);
        assertTrue(containsIgnoreCase(noTables, "COUNT(DISTINCT 授信进件客户数)"), sql);
        assertTrue(noTables.contains("SUM(授信申请金额)"), sql);
        assertTrue(noTables.contains("COUNT(1)"), sql);
    }

    /**
     * Case 6: end-to-end through QueryReqBuilder.buildStructReq, the actual rule-parser entry
     * point, with SchemaElement defaultAgg values as stored on metrics.
     */
    @Test
    void buildStructReqFromSchemaElementsIsParsable() throws Exception {
        SchemaElement sumMetric = new SchemaElement();
        sumMetric.setBizName("授信申请金额");
        sumMetric.setDefaultAgg("SUM");

        SchemaElement countDistinctMetric = new SchemaElement();
        countDistinctMetric.setBizName("授信进件客户数");
        countDistinctMetric.setDefaultAgg("COUNT_DISTINCT");

        SchemaElement recordCountMetric = new SchemaElement();
        recordCountMetric.setBizName("记录数");
        recordCountMetric.setDefaultAgg("");

        SchemaElement dataSetElement = new SchemaElement();
        dataSetElement.setName("进件数据集");
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setDataSet(dataSetElement);
        parseInfo.setQueryType(QueryType.AGGREGATE);
        parseInfo.setDateInfo(dateConf());
        parseInfo.setLimit(200);
        parseInfo.setMetrics(new java.util.HashSet<>(
                Arrays.asList(sumMetric, countDistinctMetric, recordCountMetric)));

        QueryStructReq structReq = QueryReqBuilder.buildStructReq(parseInfo);
        String sql = structReq.convert().getSql();
        assertNotNull(sql);
        assertTrue(sql.contains("SUM(授信申请金额)"), sql);
        assertTrue(containsIgnoreCase(sql, "COUNT(DISTINCT 授信进件客户数)"), sql);
        // 无 defaultAgg 的指标在 NONE 聚合下回退为 SUM（保留指标列引用）；
        // 旧的 COUNT(1) 渲染会丢指标列，导致 ParseInfoFormatProcessor 反提清空 metrics、
        // 翻译器 join 图丢模型（MetricTest 回归）
        assertTrue(sql.contains("SUM(记录数)"), sql);
        parseToPlainSelect(sql);
    }
}
