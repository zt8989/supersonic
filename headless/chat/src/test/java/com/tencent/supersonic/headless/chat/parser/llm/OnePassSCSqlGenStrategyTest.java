package com.tencent.supersonic.headless.chat.parser.llm;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.Text2SQLExemplar;
import com.tencent.supersonic.common.pojo.exception.InvalidArgumentException;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMResp;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.provider.ModelProvider;
import dev.langchain4j.service.AiServices;
import org.junit.Assert;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Issue #27: missing chatApp / chatModelConfig must fail with an explicit business exception
 * instead of a bare NPE.
 *
 * <p>
 * Exemplar 初始化时序缺陷回归：fresh 库向量库尚未灌入 exemplar 时样本池为空， 旧逻辑在 SC≥2 的自一致性路径触发 IndexOutOfBoundsException
 * 被上层吞掉退化到规则解析。 修复后：池为空显式降级为无 exemplar 生成（WARN 标记 EXEMPLAR_NOT_READY_MARKER），样本就绪时行为不变，SC=1 回归。
 */
class OnePassSCSqlGenStrategyTest {

    @Test
    void testNullChatAppConfigThrowsBusinessException() {
        LLMReq llmReq = new LLMReq();
        try {
            OnePassSCSqlGenStrategy.getRequiredChatApp(llmReq);
            Assert.fail("expect InvalidArgumentException");
        } catch (InvalidArgumentException e) {
            Assert.assertTrue(e.getMessage().contains("S2SQL_PARSER"));
        }
    }

    @Test
    void testChatAppWithoutModelConfigThrowsBusinessException() {
        LLMReq llmReq = new LLMReq();
        Map<String, ChatApp> chatAppConfig = new HashMap<>();
        chatAppConfig.put(OnePassSCSqlGenStrategy.APP_KEY, ChatApp.builder().build());
        llmReq.setChatAppConfig(chatAppConfig);
        try {
            OnePassSCSqlGenStrategy.getRequiredChatApp(llmReq);
            Assert.fail("expect InvalidArgumentException");
        } catch (InvalidArgumentException e) {
            Assert.assertTrue(e.getMessage().contains("S2SQL_PARSER"));
        }
    }

    @Test
    void testValidChatAppConfigResolved() {
        LLMReq llmReq = new LLMReq();
        Map<String, ChatApp> chatAppConfig = new HashMap<>();
        ChatApp chatApp = ChatApp.builder().chatModelConfig(new ChatModelConfig()).build();
        chatAppConfig.put(OnePassSCSqlGenStrategy.APP_KEY, chatApp);
        llmReq.setChatAppConfig(chatAppConfig);
        Assert.assertSame(chatApp, OnePassSCSqlGenStrategy.getRequiredChatApp(llmReq));
    }

    // ==================== exemplar 未就绪降级回归 ====================

    private LLMReq buildLlmReqWithChatApp() {
        LLMReq llmReq = new LLMReq();
        llmReq.setQueryId(1L);
        llmReq.setQueryText("最近7天访问用户数");
        ChatApp chatApp = ChatApp.builder().chatModelConfig(new ChatModelConfig())
                .prompt(OnePassSCSqlGenStrategy.INSTRUCTION).build();
        Map<String, ChatApp> chatAppConfig = new HashMap<>();
        chatAppConfig.put(OnePassSCSqlGenStrategy.APP_KEY, chatApp);
        llmReq.setChatAppConfig(chatAppConfig);
        return llmReq;
    }

    /**
     * 构造仅依赖 mock 的策略实例：promptHelper 样本池可控，parserConfig 走非流式同步模型。 子类与父类各有一个 parserConfig
     * 字段（同名遮蔽）：子类私有字段用 ReflectionTestUtils 注入，父类保护字段用原生反射注入。
     */
    private OnePassSCSqlGenStrategy newStrategy(PromptHelper promptHelper) throws Exception {
        OnePassSCSqlGenStrategy strategy = new OnePassSCSqlGenStrategy();
        ParserConfig parserConfig = mock(ParserConfig.class);
        when(parserConfig.getParameterValue(ParserConfig.PARSER_LLM_STREAMING_ENABLE))
                .thenReturn("false");
        ReflectionTestUtils.setField(strategy, "parserConfig", parserConfig);
        java.lang.reflect.Field parentField = SqlGenStrategy.class.getDeclaredField("parserConfig");
        parentField.setAccessible(true);
        parentField.set(strategy, parserConfig);
        ReflectionTestUtils.setField(strategy, "promptHelper", promptHelper);
        return strategy;
    }

    private PromptHelper promptHelperReturning(List<List<Text2SQLExemplar>> exemplarsList) {
        PromptHelper promptHelper = mock(PromptHelper.class);
        when(promptHelper.getFewShotExemplars(any(LLMReq.class))).thenReturn(exemplarsList);
        when(promptHelper.buildSchemaStr(any(LLMReq.class)))
                .thenReturn("DatabaseType=[H2], Table=[t1]");
        when(promptHelper.buildSideInformation(any(LLMReq.class)))
                .thenReturn("CurrentDate=[2025-01-01]");
        return promptHelper;
    }

    private OnePassSCSqlGenStrategy.SemanticSqlExtractor extractorReturning(String sql) {
        OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor =
                mock(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class);
        when(extractor.generateSemanticSql(anyString())).thenAnswer(invocation -> {
            OnePassSCSqlGenStrategy.SemanticSql semanticSql =
                    new OnePassSCSqlGenStrategy.SemanticSql();
            semanticSql.setSql(sql);
            semanticSql.setThought("test-thought");
            return semanticSql;
        });
        return extractor;
    }

    private ListAppender<ILoggingEvent> attachStrategyLogAppender() {
        Logger logger = (Logger) LoggerFactory.getLogger(OnePassSCSqlGenStrategy.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.setContext(logger.getLoggerContext());
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private void detachStrategyLogAppender(ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(OnePassSCSqlGenStrategy.class)).detachAppender(appender);
    }

    private boolean hasDegradeWarn(ListAppender<ILoggingEvent> appender) {
        return appender.list.stream().anyMatch(event -> event.getLevel() == Level.WARN && event
                .getFormattedMessage().contains(OnePassSCSqlGenStrategy.EXEMPLAR_NOT_READY_MARKER));
    }

    /** fresh 库样本池为空：不抛异常，降级为无 exemplar 的单次生成，并打 WARN 标记日志 */
    @Test
    void emptyExemplarPoolDegradesToNoExemplarGenerationWithWarnLog() throws Exception {
        PromptHelper promptHelper = promptHelperReturning(new ArrayList<>()); // 样本池为空
        OnePassSCSqlGenStrategy strategy = newStrategy(promptHelper);
        LLMReq llmReq = buildLlmReqWithChatApp();
        ListAppender<ILoggingEvent> appender = attachStrategyLogAppender();

        try (MockedStatic<ModelProvider> modelProvider = mockStatic(ModelProvider.class);
                MockedStatic<AiServices> aiServices = mockStatic(AiServices.class)) {
            modelProvider.when(() -> ModelProvider.applyThinkingLevel(any(), any()))
                    .thenAnswer(invocation -> invocation.getArgument(0));
            modelProvider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(mock(ChatModel.class));
            OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor = extractorReturning("SELECT A");
            aiServices.when(
                    () -> AiServices.create(eq(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class),
                            any(ChatModel.class)))
                    .thenReturn(extractor);

            LLMResp llmResp = strategy.generate(llmReq);

            // 修复前：getFewShotExemplars 空池触发 IndexOutOfBoundsException，被上层吞掉退化到规则解析；
            // 修复后：显式降级为无 exemplar 生成，正常返回 LLM 结果
            assertEquals("SELECT A", llmResp.getSqlOutput());
            assertNotNull(llmResp.getSqlRespMap());
            assertTrue(llmResp.getSqlRespMap().containsKey("SELECT A"));
            // exemplar 注入被跳过：fewShots 为空列表
            assertTrue(llmResp.getSqlRespMap().get("SELECT A").getFewShots().isEmpty());
            // 单次推理而非 SC 次
            verify(extractor, times(1)).generateSemanticSql(anyString());
            // prompt 的 exemplar 段为空（不含样本 SQL 标记）
            ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
            verify(extractor).generateSemanticSql(promptCaptor.capture());
            assertTrue(promptCaptor.getValue().contains("#Exemplars:"));
            assertFalse(promptCaptor.getValue().contains("SQL:"));
            // 降级 WARN 日志含预期标记
            assertTrue(hasDegradeWarn(appender), "expect exemplar-not-ready WARN log marker");
        } finally {
            detachStrategyLogAppender(appender);
        }
        // 降级后 dynamicExemplars 被置空（跳过 exemplar 注入）
        assertTrue(llmReq.getDynamicExemplars().isEmpty());
    }

    /** 样本就绪：SC=2 仍执行 2 次自一致性推理，样本照常注入 prompt，无降级日志（行为不变） */
    @Test
    void readyExemplarsKeepSelfConsistencyInference() throws Exception {
        Text2SQLExemplar exemplar1 = Text2SQLExemplar.builder().question("q1").dbSchema("s1")
                .sql("SELECT 1").similarity(0.9).build();
        Text2SQLExemplar exemplar2 = Text2SQLExemplar.builder().question("q2").dbSchema("s2")
                .sql("SELECT 2").similarity(0.8).build();
        // 两组样本内容不同 → 生成两条不同 prompt，SC=2 正常执行两次推理
        List<Text2SQLExemplar> fewShots1 = Collections.singletonList(exemplar1);
        List<Text2SQLExemplar> fewShots2 = Collections.singletonList(exemplar2);
        PromptHelper promptHelper = promptHelperReturning(Arrays.asList(fewShots1, fewShots2));
        OnePassSCSqlGenStrategy strategy = newStrategy(promptHelper);
        LLMReq llmReq = buildLlmReqWithChatApp();
        ListAppender<ILoggingEvent> appender = attachStrategyLogAppender();

        try (MockedStatic<ModelProvider> modelProvider = mockStatic(ModelProvider.class);
                MockedStatic<AiServices> aiServices = mockStatic(AiServices.class)) {
            modelProvider.when(() -> ModelProvider.applyThinkingLevel(any(), any()))
                    .thenAnswer(invocation -> invocation.getArgument(0));
            modelProvider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(mock(ChatModel.class));
            OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor = extractorReturning("SELECT A");
            aiServices.when(
                    () -> AiServices.create(eq(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class),
                            any(ChatModel.class)))
                    .thenReturn(extractor);

            LLMResp llmResp = strategy.generate(llmReq);

            assertEquals("SELECT A", llmResp.getSqlOutput());
            // SC=2 → 2 次推理（行为不变）
            verify(extractor, times(2)).generateSemanticSql(anyString());
            // 胜出 SQL 关联的样本非空（prompt 与样本的关联映射保留）
            List<Text2SQLExemplar> usedFewShots =
                    llmResp.getSqlRespMap().get("SELECT A").getFewShots();
            assertTrue(!usedFewShots.isEmpty(), "ready exemplars must be attached to sqlResp");
            // 样本就绪时不应出现降级 WARN
            assertFalse(hasDegradeWarn(appender), "ready exemplars must not log degrade warn");
        } finally {
            detachStrategyLogAppender(appender);
        }
    }

    /** SC=1 回归：单组样本、单次推理，行为与修复前一致 */
    @Test
    void selfConsistencyOneRegressionWithReadyExemplars() throws Exception {
        Text2SQLExemplar exemplar = Text2SQLExemplar.builder().question("q1").dbSchema("s1")
                .sql("SELECT 1").similarity(0.9).build();
        List<Text2SQLExemplar> fewShots = Collections.singletonList(exemplar);
        PromptHelper promptHelper = promptHelperReturning(Collections.singletonList(fewShots));
        OnePassSCSqlGenStrategy strategy = newStrategy(promptHelper);
        LLMReq llmReq = buildLlmReqWithChatApp();
        ListAppender<ILoggingEvent> appender = attachStrategyLogAppender();

        try (MockedStatic<ModelProvider> modelProvider = mockStatic(ModelProvider.class);
                MockedStatic<AiServices> aiServices = mockStatic(AiServices.class)) {
            modelProvider.when(() -> ModelProvider.applyThinkingLevel(any(), any()))
                    .thenAnswer(invocation -> invocation.getArgument(0));
            modelProvider.when(() -> ModelProvider.getChatModel(any(ChatModelConfig.class)))
                    .thenReturn(mock(ChatModel.class));
            OnePassSCSqlGenStrategy.SemanticSqlExtractor extractor = extractorReturning("SELECT B");
            aiServices.when(
                    () -> AiServices.create(eq(OnePassSCSqlGenStrategy.SemanticSqlExtractor.class),
                            any(ChatModel.class)))
                    .thenReturn(extractor);

            LLMResp llmResp = strategy.generate(llmReq);

            assertEquals("SELECT B", llmResp.getSqlOutput());
            verify(extractor, times(1)).generateSemanticSql(anyString());
            assertEquals(fewShots, llmResp.getSqlRespMap().get("SELECT B").getFewShots());
            assertFalse(hasDegradeWarn(appender), "ready exemplars must not log degrade warn");
        } finally {
            detachStrategyLogAppender(appender);
        }
    }

    /**
     * Acceptance item 23 (chatbi Q2): the prompt schema exposes PrimaryKeyField, which invites the
     * LLM to append ORDER BY id on aggregate queries. The instruction must explicitly forbid it.
     */
    @Test
    void testInstructionGuardsAgainstInvalidOrderBy() {
        String instruction = OnePassSCSqlGenStrategy.INSTRUCTION;
        Assert.assertTrue("instruction should forbid unconditional ORDER BY",
                instruction.contains("DO NOT add ORDER BY"));
        Assert.assertTrue("instruction should forbid ordering by the primary key",
                instruction.toLowerCase().contains("never use order by on the primary key"));
        Assert.assertTrue("instruction should restrict ORDER BY to grouped/aggregate columns",
                instruction.contains("grouped columns or aggregate columns"));
    }
}
