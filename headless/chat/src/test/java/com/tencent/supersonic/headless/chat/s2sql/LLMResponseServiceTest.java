package com.tencent.supersonic.headless.chat.s2sql;

import com.tencent.supersonic.headless.chat.parser.llm.LLMResponseService;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMResp;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMSqlResp;
import org.junit.Assert;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

class LLMResponseServiceTest {

    @Test
    void deduplicationSqlWeight() {
        String sql1 = "SELECT a,b,c,d FROM table1 WHERE column1 = 1 AND column2 = 2 order by a";
        String sql2 = "SELECT d,c,b,a FROM table1 WHERE column2 = 2 AND column1 = 1 order by a";

        LLMResp llmResp = new LLMResp();
        Map<String, LLMSqlResp> sqlWeight = new HashMap<>();
        sqlWeight.put(sql1, LLMSqlResp.builder().sqlWeight(0.20).build());
        sqlWeight.put(sql2, LLMSqlResp.builder().sqlWeight(0.80).build());

        llmResp.setSqlRespMap(sqlWeight);
        LLMResponseService llmResponseService = new LLMResponseService();
        Map<String, LLMSqlResp> deduplicationSqlResp =
                llmResponseService.getDeduplicationSqlResp(0, llmResp);

        Assert.assertEquals(deduplicationSqlResp.size(), 1);

        sql1 = "SELECT a,b,c,d FROM table1 WHERE column1 = 1 AND column2 = 2 order by a";
        sql2 = "SELECT d,c,b,a FROM table1 WHERE column2 = 2 AND column1 = 1 order by a";

        LLMResp llmResp2 = new LLMResp();
        Map<String, LLMSqlResp> sqlWeight2 = new HashMap<>();
        sqlWeight2.put(sql1, LLMSqlResp.builder().sqlWeight(0.20).build());
        sqlWeight2.put(sql2, LLMSqlResp.builder().sqlWeight(0.80).build());

        llmResp2.setSqlRespMap(sqlWeight2);
        deduplicationSqlResp = llmResponseService.getDeduplicationSqlResp(0, llmResp2);

        Assert.assertEquals(deduplicationSqlResp.size(), 1);

        sql1 = "SELECT a,b,c,d,e FROM table1 WHERE column1 = 1 AND column2 = 2 order by a";
        sql2 = "SELECT d,c,b,a FROM table1 WHERE column2 = 2 AND column1 = 1 order by a";

        LLMResp llmResp3 = new LLMResp();
        Map<String, LLMSqlResp> sqlWeight3 = new HashMap<>();
        sqlWeight3.put(sql1, LLMSqlResp.builder().sqlWeight(0.20).build());
        sqlWeight3.put(sql2, LLMSqlResp.builder().sqlWeight(0.80).build());
        llmResp3.setSqlRespMap(sqlWeight3);
        deduplicationSqlResp = llmResponseService.getDeduplicationSqlResp(0, llmResp3);

        Assert.assertEquals(deduplicationSqlResp.size(), 2);
    }

    /**
     * session-tree② 稳定失败的根因回归：SUM 聚合候选与裸列候选字段集归一化后相同，
     * 修复前被塌缩为 1 个候选（丢失聚合候选）；修复后语义结构不同必须都保留。
     */
    @Test
    void deduplicationKeepsAggregateAndBareColumnCandidates() {
        String aggregateSql = "SELECT SUM(访问次数) FROM 超音数 WHERE department = 'HR'";
        String bareColumnSql = "SELECT 访问次数 FROM 超音数 WHERE department = 'HR'";

        LLMResp llmResp = new LLMResp();
        Map<String, LLMSqlResp> sqlRespMap = new HashMap<>();
        sqlRespMap.put(aggregateSql, LLMSqlResp.builder().sqlWeight(0.5D).build());
        sqlRespMap.put(bareColumnSql, LLMSqlResp.builder().sqlWeight(0.5D).build());
        llmResp.setSqlRespMap(sqlRespMap);

        Map<String, LLMSqlResp> result =
                new LLMResponseService().getDeduplicationSqlResp(0, llmResp);

        Assert.assertEquals(result.size(), 2);
        Assert.assertTrue(result.containsKey(aggregateSql));
        Assert.assertTrue(result.containsKey(bareColumnSql));
    }

    /**
     * 完全相同的 SQL 仍去重；大小写/空白/列序差异（形态归一化后一致）仍去重为 1。
     */
    @Test
    void deduplicationStillCollapsesEquivalentSql() {
        LLMResponseService llmResponseService = new LLMResponseService();

        // 完全相同的 SQL：仍去重为 1
        String sql = "SELECT SUM(访问次数) FROM 超音数 WHERE department = 'HR'";
        LLMResp sameResp = new LLMResp();
        Map<String, LLMSqlResp> sameMap = new HashMap<>();
        sameMap.put(sql, LLMSqlResp.builder().sqlWeight(1.0D).build());
        sameResp.setSqlRespMap(sameMap);
        Assert.assertEquals(
                llmResponseService.getDeduplicationSqlResp(0, sameResp).size(), 1);

        // 大小写/空白差异：仍判等去重为 1
        String lowerSql = "select sum(访问次数) from 超音数 where department = 'HR'";
        String spacedSql = "SELECT SUM( 访问次数 ) FROM 超音数 WHERE department = 'HR'";
        LLMResp variantResp = new LLMResp();
        Map<String, LLMSqlResp> variantMap = new HashMap<>();
        variantMap.put(lowerSql, LLMSqlResp.builder().sqlWeight(0.5D).build());
        variantMap.put(spacedSql, LLMSqlResp.builder().sqlWeight(0.5D).build());
        variantResp.setSqlRespMap(variantMap);
        Assert.assertEquals(
                llmResponseService.getDeduplicationSqlResp(0, variantResp).size(), 1);
    }

    /**
     * 非法 SQL 不参与判等、不中断去重：合法候选必须完整保留。
     * （用 LinkedHashMap 固定插入顺序，覆盖“合法候选先入结果集、非法 SQL 后到”的边界）
     */
    @Test
    void deduplicationSkipsInvalidSqlWithoutBreakingValidCandidates() {
        String validSql = "SELECT SUM(访问次数) FROM 超音数 WHERE department = 'HR'";
        String invalidSql = "SELECT SUM(访问次数) FROM 超音数 WHERE department = ";

        LLMResp llmResp = new LLMResp();
        Map<String, LLMSqlResp> sqlRespMap = new LinkedHashMap<>();
        sqlRespMap.put(validSql, LLMSqlResp.builder().sqlWeight(0.5D).build());
        sqlRespMap.put(invalidSql, LLMSqlResp.builder().sqlWeight(0.5D).build());
        llmResp.setSqlRespMap(sqlRespMap);

        Map<String, LLMSqlResp> result =
                new LLMResponseService().getDeduplicationSqlResp(0, llmResp);

        Assert.assertEquals(result.size(), 1);
        Assert.assertTrue(result.containsKey(validSql));
    }
}
