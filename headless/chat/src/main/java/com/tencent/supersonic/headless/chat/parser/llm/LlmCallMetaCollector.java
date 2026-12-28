package com.tencent.supersonic.headless.chat.parser.llm;

import com.tencent.supersonic.common.pojo.ChatModelConfig;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 大模型调用元数据采集器（issue #75 会话树 assistant.meta 落库）： 解析链路里每次真实大模型调用的 provider/model/tokens/耗时，按 queryId
 * 归集， 由 chat/server 的会话树记录器在解析完成后 drain。
 *
 * <p>
 * meta 来源 langchain4j ChatResponse.tokenUsage()（同步模型直接可读；流式模型经 StreamingChatModelAdapter 还原的完整
 * ChatResponse 同样可读）。底层拿不到的字段为 null， 落库时省略，不造数（cached_tokens 等 1.0.1 公共 API 未透出的字段本期不采集）。
 * </p>
 */
@Slf4j
public final class LlmCallMetaCollector {

    /** 一次大模型调用的元数据（拿不到的字段保持 null） */
    @Data
    @Builder
    public static class CallMeta {
        private String provider;
        private String modelName;
        private String thinkingLevel;
        private Double temperature;
        private Integer inputTokens;
        private Integer outputTokens;
        private Integer totalTokens;
        private Long costMs;
    }

    private static final Map<Long, List<CallMeta>> COLLECTED = new ConcurrentHashMap<>();

    private LlmCallMetaCollector() {}

    public static void record(Long queryId, CallMeta meta) {
        if (queryId == null || meta == null) {
            return;
        }
        COLLECTED.computeIfAbsent(queryId, k -> new CopyOnWriteArrayList<>()).add(meta);
    }

    /** 取走该 queryId 的全部调用元数据（解析结束时由会话树记录器调用） */
    public static List<CallMeta> drain(Long queryId) {
        if (queryId == null) {
            return Collections.emptyList();
        }
        List<CallMeta> metas = COLLECTED.remove(queryId);
        return metas == null ? Collections.emptyList() : metas;
    }

    /**
     * 用记录代理包装解析链路的大模型：拦截 {@code chat(ChatRequest)}，读取响应 tokenUsage/metadata， 归集 CallMeta
     * 后原样返回响应。代理只读不改请求与响应，流式适配器实例同样适用。
     */
    public static ChatModel wrap(Long queryId, ChatModelConfig config, ChatModel delegate) {
        if (queryId == null || delegate == null) {
            return delegate;
        }
        String provider = config == null ? null : config.getProvider();
        String modelName = config == null ? null : config.getModelName();
        String thinkingLevel = config == null ? null : config.getReasoningEffort();
        Double temperature = config == null ? null : config.getTemperature();
        return (ChatModel) Proxy.newProxyInstance(ChatModel.class.getClassLoader(),
                new Class<?>[] {ChatModel.class}, (proxy, method, args) -> {
                    try {
                        if ("chat".equals(method.getName()) && args != null && args.length == 1
                                && args[0] instanceof ChatRequest) {
                            long start = System.nanoTime();
                            ChatResponse response = (ChatResponse) method.invoke(delegate, args);
                            long costMs = (System.nanoTime() - start) / 1_000_000L;
                            recordCallMeta(queryId, provider, modelName, thinkingLevel, temperature,
                                    response, costMs);
                            return response;
                        }
                    } catch (Exception e) {
                        // 记录失败不影响调用本身
                        log.debug("llm call meta record failed: {}", e.getMessage());
                    }
                    return method.invoke(delegate, args);
                });
    }

    private static void recordCallMeta(Long queryId, String provider, String modelName,
            String thinkingLevel, Double temperature, ChatResponse response, long costMs) {
        Integer input = null;
        Integer output = null;
        Integer total = null;
        if (response != null && response.tokenUsage() != null) {
            input = response.tokenUsage().inputTokenCount();
            output = response.tokenUsage().outputTokenCount();
            total = response.tokenUsage().totalTokenCount();
        }
        record(queryId,
                CallMeta.builder().provider(provider).modelName(modelName)
                        .thinkingLevel(thinkingLevel).temperature(temperature).inputTokens(input)
                        .outputTokens(output).totalTokens(total).costMs(costMs).build());
    }
}
