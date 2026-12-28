package com.tencent.supersonic.headless.chat.parser.llm;

import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.service.ExemplarService;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Exemplar 初始化时序缺陷回归：fresh 库向量库尚未灌入 exemplar 时样本池为空， 旧逻辑在 SC≥2 的自一致性路径触发
 * IndexOutOfBoundsException（noSame.get(-1)）被上层吞掉退化到规则解析。 修复后：池为空显式返回空列表（调用方降级）， 样本就绪时选取行为不变，SC=1
 * 回归。
 */
class PromptHelperTest {

    private static final String QUERY = "最近7天访问用户数";

    private ParserConfig parserConfig;
    private ExemplarService exemplarService;
    private PromptHelper promptHelper;

    @BeforeEach
    void setUp() {
        parserConfig = mock(ParserConfig.class);
        exemplarService = mock(ExemplarService.class);
        promptHelper = new PromptHelper();
        ReflectionTestUtils.setField(promptHelper, "parserConfig", parserConfig);
        ReflectionTestUtils.setField(promptHelper, "exemplarService", exemplarService);
    }

    private LLMReq buildLlmReq() {
        LLMReq llmReq = new LLMReq();
        llmReq.setQueryText(QUERY);
        llmReq.setDynamicExemplars(new ArrayList<>());
        return llmReq;
    }

    private void stubParserConfig(int recallNumber, int fewShotNumber, int scNumber) {
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER))
                .thenReturn(String.valueOf(recallNumber));
        when(parserConfig.getParameterValue(ParserConfig.PARSER_FEW_SHOT_NUMBER))
                .thenReturn(String.valueOf(fewShotNumber));
        when(parserConfig.getParameterValue(ParserConfig.PARSER_SELF_CONSISTENCY_NUMBER))
                .thenReturn(String.valueOf(scNumber));
    }

    private Text2SQLExemplar exemplar(String question, double similarity) {
        return Text2SQLExemplar.builder().question(question).dbSchema("schema").sql("SELECT 1")
                .similarity(similarity).build();
    }

    @Test
    void emptyExemplarPoolReturnsEmptyListInsteadOfThrowing() {
        stubParserConfig(10, 3, 2); // SC≥2 的自一致性路径
        when(exemplarService.recallExemplars(QUERY, 10)).thenReturn(new ArrayList<>());

        // 修复前：样本池为空 → noSame.get(-1) 抛 IndexOutOfBoundsException
        List<List<Text2SQLExemplar>> result = promptHelper.getFewShotExemplars(buildLlmReq());

        // 修复后：按契约显式返回空列表，作为"exemplar 未就绪"的降级信号
        assertTrue(result.isEmpty());
    }

    @Test
    void readyExemplarsProduceSelfConsistencySets() {
        stubParserConfig(10, 3, 2);
        List<Text2SQLExemplar> recalled = Arrays.asList(exemplar("q1", 0.90), exemplar("q2", 0.80),
                exemplar("q3", 0.70), exemplar("q4", 0.60), exemplar("q5", 0.50));
        when(exemplarService.recallExemplars(QUERY, 10)).thenReturn(recalled);

        List<List<Text2SQLExemplar>> result = promptHelper.getFewShotExemplars(buildLlmReq());

        assertEquals(2, result.size()); // SC=2 → 2 组样本
        for (List<Text2SQLExemplar> fewShots : result) {
            assertTrue(!fewShots.isEmpty() && fewShots.size() <= 3); // 非空且不超过 fewShot 上限
            assertTrue(fewShots.contains(recalled.get(0))); // 最像样本始终入选
        }
    }

    @Test
    void selfConsistencyOneReturnsSingleSet() {
        stubParserConfig(10, 3, 1);
        List<Text2SQLExemplar> recalled = Arrays.asList(exemplar("q1", 0.90), exemplar("q2", 0.80));
        when(exemplarService.recallExemplars(QUERY, 10)).thenReturn(recalled);

        List<List<Text2SQLExemplar>> result = promptHelper.getFewShotExemplars(buildLlmReq());

        assertEquals(1, result.size());
        assertEquals(2, result.get(0).size());
    }

    @Test
    void allHighSimilarityExemplarsDoNotThrow() {
        stubParserConfig(10, 3, 2);
        // 全部相似度 > 0.989 → noSame 为空，修复前 noSame.get(-1) 同样越界
        List<Text2SQLExemplar> recalled =
                Arrays.asList(exemplar("q1", 0.999), exemplar("q2", 0.995));
        when(exemplarService.recallExemplars(QUERY, 10)).thenReturn(recalled);

        List<List<Text2SQLExemplar>> result = promptHelper.getFewShotExemplars(buildLlmReq());

        // 修复后：高相似样本全部作为提示语注入，不抛异常，行为与样本就绪时一致
        assertEquals(2, result.size());
        for (List<Text2SQLExemplar> fewShots : result) {
            assertEquals(recalled, fewShots);
        }
    }

    @Test
    void recallWithNonPositiveNumberReturnsEmptyList() {
        // 检索服务空集合返回契约：num 非正数 → 空列表，不触达向量库
        stubParserConfig(10, 3, 2);
        LLMReq llmReq = buildLlmReq();
        llmReq.setDynamicExemplars(new ArrayList<>());
        when(parserConfig.getParameterValue(ParserConfig.PARSER_EXEMPLAR_RECALL_NUMBER))
                .thenReturn("0"); // recallNumber=0 → recallSize=0，不召回

        List<List<Text2SQLExemplar>> result = promptHelper.getFewShotExemplars(llmReq);

        assertTrue(result.isEmpty());
        // recallSize<=0 时不触达检索服务
        Mockito.verifyNoInteractions(exemplarService);
    }
}
