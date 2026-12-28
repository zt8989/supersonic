package com.tencent.supersonic.common.e2e;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * LLM 客户端边界的 record/replay 包装（流式模型）。replay 逐片回放录制时的分片形态
 * （{@link StreamingChatResponseHandler#onPartialResponse} 序列 + 完整 {@link ChatResponse} 收尾）； record
 * 透传 live 流并在收尾时把「分片序列 + 完整响应」落盘金样。同步回调，不改变上游线程语义 （StreamingChatModelAdapter 以 latch 等待，同步回调天然兼容）。
 */
@Slf4j
public class E2eReplayStreamingChatModel implements StreamingChatModel {

    private final StreamingChatModel inner;
    private final E2eLlmMode mode;
    private final E2eLlmFixtureStore store;
    private final String scenario;

    public E2eReplayStreamingChatModel(StreamingChatModel inner, E2eLlmMode mode,
            E2eLlmFixtureStore store, String scenario) {
        this.inner = inner;
        this.mode = mode;
        this.store = store;
        this.scenario = scenario;
    }

    @Override
    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
        String fingerprint = E2eLlmFingerprints.fingerprint(request.messages());
        if (mode == E2eLlmMode.REPLAY) {
            replay(request, handler, fingerprint);
            return;
        }
        List<String> chunks = new ArrayList<>();
        inner.chat(request, new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String token) {
                chunks.add(token);
                handler.onPartialResponse(token);
            }

            @Override
            public void onCompleteResponse(ChatResponse response) {
                try {
                    store.recordInteraction(scenario, request.messages(), fingerprint,
                            E2eReplayChatModel.toRecorded(request, response, chunks));
                } catch (Exception e) {
                    log.error("[e2e-record] 流式金样落盘失败 scenario={}", scenario, e);
                }
                handler.onCompleteResponse(response);
            }

            @Override
            public void onError(Throwable error) {
                handler.onError(error);
            }
        });
    }

    private void replay(ChatRequest request, StreamingChatResponseHandler handler,
            String fingerprint) {
        E2eRecordedInteraction recorded = store.resolveForReplay(scenario, fingerprint);
        ChatResponse response = E2eReplayChatModel.rebuildResponse(recorded);
        List<String> chunks = recorded.getStreamChunks();
        if (chunks == null || chunks.isEmpty()) {
            String text = recorded.getResponse() != null && recorded.getResponse().getText() != null
                    ? recorded.getResponse().getText()
                    : "";
            chunks = text.isEmpty() ? List.of("") : List.of(text);
        }
        for (String chunk : chunks) {
            handler.onPartialResponse(chunk);
        }
        if (response.aiMessage() == null || response.aiMessage().text() == null) {
            response = ChatResponse.builder().aiMessage(AiMessage.from("")).build();
        }
        handler.onCompleteResponse(response);
    }

    @Override
    public ChatRequestParameters defaultRequestParameters() {
        return inner != null ? inner.defaultRequestParameters()
                : StreamingChatModel.super.defaultRequestParameters();
    }

    @Override
    public List<ChatModelListener> listeners() {
        return inner != null ? inner.listeners() : StreamingChatModel.super.listeners();
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return inner != null ? inner.supportedCapabilities()
                : StreamingChatModel.super.supportedCapabilities();
    }

    @Override
    public String toString() {
        return "E2eReplayStreamingChatModel{" + "mode=" + mode + ", scenario=" + scenario + "}";
    }
}
