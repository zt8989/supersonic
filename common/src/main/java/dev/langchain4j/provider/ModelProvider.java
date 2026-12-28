package dev.langchain4j.provider;

import com.tencent.supersonic.common.config.EmbeddingModelParameterConfig;
import com.tencent.supersonic.common.e2e.E2eLlmReplaySupport;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.EmbeddingModelConfig;
import com.tencent.supersonic.common.util.ContextUtils;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.BeanUtils;

import java.util.HashMap;
import java.util.Map;

public class ModelProvider {

    public static final ChatModelConfig DEMO_CHAT_MODEL =
            ChatModelConfig.builder().provider("OPEN_AI").baseUrl("https://api.openai.com/v1")
                    .apiKey("demo").modelName("gpt-4o-mini").temperature(0.0).timeOut(60L).build();

    private static final Map<String, ModelFactory> factories = new HashMap<>();

    public static void add(String provider, ModelFactory modelFactory) {
        factories.put(provider, modelFactory);
    }

    public static ChatModel getChatModel() {
        return getChatModel((ChatModelConfig) null);
    }

    public static ChatModel getChatModel(ChatModelConfig modelConfig) {
        if (modelConfig == null || StringUtils.isBlank(modelConfig.getProvider())
                || StringUtils.isBlank(modelConfig.getBaseUrl())) {
            modelConfig = DEMO_CHAT_MODEL;
        }
        ModelFactory modelFactory = factories.get(modelConfig.getProvider().toUpperCase());
        if (modelFactory != null) {
            // e2e 验收 LLM 边界：record/replay 模式包装（live 原样透传，见 E2eLlmReplaySupport）
            return E2eLlmReplaySupport.wrapChatModel(modelFactory.createChatModel(modelConfig));
        }

        throw new RuntimeException(
                "Unsupported ChatLanguageModel provider: " + modelConfig.getProvider());
    }

    /**
     * 按助理场景（ChatApp）创建模型：克隆模型配置并把助理选择的思考强度注入 reasoningEffort。 强度不在该模型的 thinkingLevels
     * 允许集合内时忽略（不报错，按 provider 约定不支持即忽略）。
     */
    public static ChatModel getChatModel(ChatApp chatApp) {
        return getChatModel(
                applyThinkingLevel(chatApp.getChatModelConfig(), chatApp.getThinkingLevel()));
    }

    /**
     * 克隆 ChatModelConfig 并注入思考强度，避免污染 AgentServiceImpl.convert 预注入的共享配置对象。 thinkingLevel
     * 非法（模型未配置可选集合或不在集合内）时返回原配置（不启用思考强度）。
     */
    public static ChatModelConfig applyThinkingLevel(ChatModelConfig modelConfig,
            String thinkingLevel) {
        if (modelConfig == null || StringUtils.isBlank(thinkingLevel)) {
            return modelConfig;
        }
        if (modelConfig.getThinkingLevels() == null
                || !modelConfig.getThinkingLevels().contains(thinkingLevel)) {
            return modelConfig;
        }
        ChatModelConfig cloned = new ChatModelConfig();
        BeanUtils.copyProperties(modelConfig, cloned);
        cloned.setReasoningEffort(thinkingLevel);
        return cloned;
    }

    /**
     * 取流式模型；该 provider 不支持流式时返回 null（由调用方决定回退同步），不抛异常。
     */
    public static StreamingChatModel getChatStreamingModelIfSupported(ChatModelConfig modelConfig) {
        if (modelConfig == null || StringUtils.isBlank(modelConfig.getProvider())
                || StringUtils.isBlank(modelConfig.getBaseUrl())) {
            modelConfig = DEMO_CHAT_MODEL;
        }
        ModelFactory modelFactory = factories.get(modelConfig.getProvider().toUpperCase());
        if (modelFactory != null) {
            // e2e 验收 LLM 边界：流式模型同样包装（不支持流式返回 null 的语义不变）
            return E2eLlmReplaySupport
                    .wrapStreamingModel(modelFactory.createChatStreamingModel(modelConfig));
        }
        return null;
    }

    public static StreamingChatModel getChatStreamingModel(ChatModelConfig modelConfig) {
        if (modelConfig == null || StringUtils.isBlank(modelConfig.getProvider())
                || StringUtils.isBlank(modelConfig.getBaseUrl())) {
            modelConfig = DEMO_CHAT_MODEL;
        }
        ModelFactory modelFactory = factories.get(modelConfig.getProvider().toUpperCase());
        if (modelFactory != null) {
            // e2e 验收 LLM 边界：流式模型同样包装
            return E2eLlmReplaySupport
                    .wrapStreamingModel(modelFactory.createChatStreamingModel(modelConfig));
        }

        throw new RuntimeException(
                "Unsupported ChatLanguageModel provider: " + modelConfig.getProvider());
    }

    public static EmbeddingModel getEmbeddingModel() {
        return getEmbeddingModel(null);
    }

    public static EmbeddingModel getEmbeddingModel(EmbeddingModelConfig embeddingModel) {
        if (embeddingModel == null || StringUtils.isBlank(embeddingModel.getProvider())) {
            EmbeddingModelParameterConfig parameterConfig =
                    ContextUtils.getBean(EmbeddingModelParameterConfig.class);
            embeddingModel = parameterConfig.convert();
        }
        ModelFactory modelFactory = factories.get(embeddingModel.getProvider().toUpperCase());
        if (modelFactory != null) {
            return modelFactory.createEmbeddingModel(embeddingModel);
        }

        throw new RuntimeException(
                "Unsupported EmbeddingModel provider: " + embeddingModel.getProvider());
    }
}
