package com.tencent.supersonic.headless.chat.parser.llm;

import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.util.StreamingChatModelAdapter;
import com.tencent.supersonic.headless.chat.parser.ParserConfig;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMReq;
import com.tencent.supersonic.headless.chat.query.llm.s2sql.LLMResp;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.provider.ModelProvider;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_LLM_STREAMING_ENABLE;
import static com.tencent.supersonic.headless.chat.parser.ParserConfig.PARSER_LLM_STREAMING_IDLE_TIMEOUT;

/**
 * SqlGenStrategy abstracts generation step so that different LLM prompting strategies can be
 * implemented.
 */
@Service
public abstract class SqlGenStrategy implements InitializingBean {

    @Autowired
    protected PromptHelper promptHelper;

    @Autowired
    protected ParserConfig parserConfig;

    protected ChatModel getChatLanguageModel(ChatModelConfig modelConfig) {
        return getChatLanguageModel(modelConfig, null);
    }

    /**
     * 取解析链路用的大模型（issue #69）：默认走流式模型 + 空闲超时； 开关关闭（s2.parser.llm.streaming.enable=false）或 provider
     * 不支持流式（如 Dify）时回退同步模型。 流式首包到达时通过 {@link LlmStreamEventPublisher} 派发 thinking_start。
     *
     * @param queryId 当前解析的问题 id，用于关联首包监听器；可为 null（无 SSE 订阅时事件自然丢弃）
     */
    protected ChatModel getChatLanguageModel(ChatModelConfig modelConfig, Long queryId) {
        boolean streamingEnabled =
                Boolean.parseBoolean(parserConfig.getParameterValue(PARSER_LLM_STREAMING_ENABLE));
        ChatModel chatModel;
        if (streamingEnabled) {
            StreamingChatModel streamingModel =
                    ModelProvider.getChatStreamingModelIfSupported(modelConfig);
            if (streamingModel != null) {
                long idleTimeoutMs = resolveIdleTimeoutMs();
                chatModel = new StreamingChatModelAdapter(streamingModel, idleTimeoutMs,
                        idleTimeoutMs, streamCallbackFor(queryId));
            } else {
                chatModel = ModelProvider.getChatModel(modelConfig);
            }
        } else {
            chatModel = ModelProvider.getChatModel(modelConfig);
        }
        // 会话树 assistant.meta：包装真实调用，归集 provider/model/tokenUsage/耗时（issue #75）
        return LlmCallMetaCollector.wrap(queryId, modelConfig, chatModel);
    }

    /**
     * 流式回调 → 标准事件转发（issue #69）：首个数据块发 message_start，之后每个数据块发 message_delta，流正常结束发
     * message_end，流异常结束发 error（带真实原因）。 langchain4j 0.36.2 不透出 reasoning_content，thinking_*
     * 事件由监听器接口保留、 后端拿到 provider 推理信号时另行触发。
     */
    private StreamingChatModelAdapter.StreamingCallback streamCallbackFor(Long queryId) {
        return new StreamingChatModelAdapter.StreamingCallback() {
            @Override
            public void onFirstChunk(String token) {
                LlmStreamEventPublisher.fireMessageStart(queryId);
            }

            @Override
            public void onChunk(String token) {
                if (LlmStreamEventPublisher.hasText(token)) {
                    LlmStreamEventPublisher.fireMessageDelta(queryId, token);
                }
            }

            @Override
            public void onCompleted() {
                LlmStreamEventPublisher.fireMessageEnd(queryId);
            }

            @Override
            public void onError(Throwable t) {
                LlmStreamEventPublisher.fireError(queryId, "llm_stream_error",
                        t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            }
        };
    }

    private long resolveIdleTimeoutMs() {
        try {
            long seconds = Long.parseLong(
                    parserConfig.getParameterValue(PARSER_LLM_STREAMING_IDLE_TIMEOUT).trim());
            if (seconds > 0) {
                return seconds * 1000L;
            }
        } catch (Exception e) {
            // 配置非法时用默认 30s
        }
        return 30_000L;
    }

    public abstract LLMResp generate(LLMReq llmReq);
}
