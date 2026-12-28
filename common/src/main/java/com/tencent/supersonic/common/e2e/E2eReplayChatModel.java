package com.tencent.supersonic.common.e2e;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.TokenUsage;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Set;

/**
 * LLM 客户端边界的 record/replay 包装（同步模型）。replay 不外呼任何大模型； record 透传 live 调用并把请求/响应对落盘金样。模式与场景 key
 * 在包装创建时捕获 （解析链路存在 parallelStream 等线程切换，实例级快照不受影响）。
 */
@Slf4j
public class E2eReplayChatModel implements ChatModel {

    private final ChatModel inner;
    private final E2eLlmMode mode;
    private final E2eLlmFixtureStore store;
    /** 创建该包装时所在线程的场景 key（HTTP 过滤器/流式线程池传播写入） */
    private final String scenario;

    public E2eReplayChatModel(ChatModel inner, E2eLlmMode mode, E2eLlmFixtureStore store,
            String scenario) {
        this.inner = inner;
        this.mode = mode;
        this.store = store;
        this.scenario = scenario;
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        String fingerprint = E2eLlmFingerprints.fingerprint(request.messages());
        if (mode == E2eLlmMode.REPLAY) {
            E2eRecordedInteraction recorded = store.resolveForReplay(scenario, fingerprint);
            return rebuildResponse(recorded);
        }
        ChatResponse response = inner.chat(request);
        try {
            store.recordInteraction(scenario, request.messages(), fingerprint,
                    toRecorded(request, response, null));
        } catch (Exception e) {
            // 落盘失败不影响 live 调用本身，但必须大声提示（否则金样静默缺失）
            log.error("[e2e-record] 金样落盘失败 scenario={}", scenario, e);
        }
        return response;
    }

    @Override
    public ChatRequestParameters defaultRequestParameters() {
        return inner.defaultRequestParameters();
    }

    @Override
    public List<ChatModelListener> listeners() {
        return inner.listeners();
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return inner.supportedCapabilities();
    }

    @Override
    public String toString() {
        return "E2eReplayChatModel{" + "mode=" + mode + ", scenario=" + scenario + "}";
    }

    static E2eRecordedInteraction toRecorded(ChatRequest request, ChatResponse response,
            List<String> streamChunks) {
        E2eRecordedInteraction interaction = new E2eRecordedInteraction();
        interaction.setStreamChunks(streamChunks);
        E2eRecordedInteraction.ResponseSnapshot snapshot =
                new E2eRecordedInteraction.ResponseSnapshot();
        if (response.aiMessage() != null) {
            snapshot.setText(response.aiMessage().text());
            snapshot.setAiMessageJson(ChatMessageSerializer.messageToJson(response.aiMessage()));
        }
        if (response.finishReason() != null) {
            snapshot.setFinishReason(response.finishReason().name());
        }
        if (response.tokenUsage() != null) {
            E2eRecordedInteraction.TokenUsageSnapshot usage =
                    new E2eRecordedInteraction.TokenUsageSnapshot();
            usage.setInputTokenCount(response.tokenUsage().inputTokenCount());
            usage.setOutputTokenCount(response.tokenUsage().outputTokenCount());
            usage.setTotalTokenCount(response.tokenUsage().totalTokenCount());
            snapshot.setTokenUsage(usage);
        }
        interaction.setResponse(snapshot);
        return interaction;
    }

    /** 用金样重建 ChatResponse：优先 langchain4j 序列化形态，兜底纯文本 */
    static ChatResponse rebuildResponse(E2eRecordedInteraction recorded) {
        AiMessage aiMessage = null;
        if (recorded.getResponse() != null) {
            if (StringUtils.isNotBlank(recorded.getResponse().getAiMessageJson())) {
                try {
                    ChatMessage message = ChatMessageDeserializer
                            .messageFromJson(recorded.getResponse().getAiMessageJson());
                    if (message instanceof AiMessage) {
                        aiMessage = (AiMessage) message;
                    }
                } catch (Exception e) {
                    log.warn("[e2e-replay] aiMessageJson 反序列化失败，回退纯文本重建", e);
                }
            }
            if (aiMessage == null) {
                aiMessage =
                        AiMessage.from(StringUtils.defaultString(recorded.getResponse().getText()));
            }
        } else {
            aiMessage = AiMessage.from("");
        }
        ChatResponse.Builder builder = ChatResponse.builder().aiMessage(aiMessage);
        if (recorded.getResponse() != null) {
            if (StringUtils.isNotBlank(recorded.getResponse().getFinishReason())) {
                builder.finishReason(
                        FinishReason.valueOf(recorded.getResponse().getFinishReason()));
            }
            E2eRecordedInteraction.TokenUsageSnapshot usage =
                    recorded.getResponse().getTokenUsage();
            if (usage != null) {
                builder.tokenUsage(new TokenUsage(usage.getInputTokenCount(),
                        usage.getOutputTokenCount(), usage.getTotalTokenCount()));
            }
        }
        return builder.build();
    }
}
