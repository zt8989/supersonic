package com.tencent.supersonic.headless.chat.parser.llm;

import com.tencent.supersonic.common.pojo.ChatModelConfig;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;

/**
 * 大模型调用元数据采集器单测（issue #75 assistant.meta 落库）：代理只读不改请求响应， tokenUsage/耗时归集到 queryId，drain 取走后清空。
 */
class LlmCallMetaCollectorTest {

    @Test
    void proxyRecordsTokenUsageAndDelegatesResponse() {
        Long queryId = 100L;
        ChatModelConfig config = new ChatModelConfig();
        config.setProvider("OPEN_AI");
        config.setModelName("gpt-4o-mini");
        config.setReasoningEffort("high");
        config.setTemperature(0.2);

        ChatResponse expected =
                ChatResponse.builder().aiMessage(AiMessage.from("{\"sql\":\"SELECT 1\"}"))
                        .tokenUsage(new TokenUsage(120, 30, 150)).modelName("gpt-4o-mini").build();
        ChatModel delegate = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                return expected;
            }
        };
        ChatModel wrapped = LlmCallMetaCollector.wrap(queryId, config, delegate);

        ChatRequest request = ChatRequest.builder()
                .messages(List.<ChatMessage>of(dev.langchain4j.data.message.UserMessage.from("问题")))
                .build();
        ChatResponse actual = wrapped.chat(request);

        Assertions.assertSame(expected, actual, "代理必须原样返回响应");
        List<LlmCallMetaCollector.CallMeta> metas = LlmCallMetaCollector.drain(queryId);
        Assertions.assertEquals(1, metas.size());
        LlmCallMetaCollector.CallMeta meta = metas.get(0);
        Assertions.assertEquals("OPEN_AI", meta.getProvider());
        Assertions.assertEquals("gpt-4o-mini", meta.getModelName());
        Assertions.assertEquals("high", meta.getThinkingLevel());
        Assertions.assertEquals(0.2, meta.getTemperature());
        Assertions.assertEquals(120, meta.getInputTokens());
        Assertions.assertEquals(30, meta.getOutputTokens());
        Assertions.assertEquals(150, meta.getTotalTokens());
        Assertions.assertTrue(meta.getCostMs() >= 0);

        // drain 取走后清空
        Assertions.assertTrue(LlmCallMetaCollector.drain(queryId).isEmpty());
    }

    @Test
    void wrapWithNullQueryIdReturnsDelegate() {
        ChatModel delegate = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                return null;
            }
        };
        Assertions.assertSame(delegate, LlmCallMetaCollector.wrap(null, null, delegate));
    }

    @Test
    void proxyIsChatModelInstance() {
        ChatModel delegate = new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                return null;
            }
        };
        ChatModel wrapped = LlmCallMetaCollector.wrap(9L, new ChatModelConfig(), delegate);
        Assertions.assertTrue(Proxy.isProxyClass(wrapped.getClass()));
        Assertions.assertInstanceOf(ChatModel.class, wrapped);
    }
}
