package dev.langchain4j.provider;

import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.EmbeddingModelConfig;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Service;

import java.time.Duration;

@Service
public class OpenAiModelFactory implements ModelFactory, InitializingBean {

    public static final String PROVIDER = "OPEN_AI";
    public static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    public static final String DEFAULT_MODEL_NAME = "gpt-4o-mini";
    public static final String DEFAULT_EMBEDDING_MODEL_NAME = "text-embedding-ada-002";

    @Override
    public ChatModel createChatModel(ChatModelConfig modelConfig) {
        OpenAiChatModel.OpenAiChatModelBuilder openAiChatModelBuilder = OpenAiChatModel.builder()
                .baseUrl(modelConfig.getBaseUrl()).modelName(modelConfig.getModelName())
                .apiKey(modelConfig.keyDecrypt()).temperature(modelConfig.getTemperature())
                .topP(modelConfig.getTopP()).maxRetries(modelConfig.getMaxRetries())
                .timeout(Duration.ofSeconds(modelConfig.getTimeOut()))
                .logRequests(modelConfig.getLogRequests())
                .logResponses(modelConfig.getLogResponses());
        if (modelConfig.getJsonFormat() != null && modelConfig.getJsonFormat()) {
            openAiChatModelBuilder.strictJsonSchema(true)
                    .responseFormat(modelConfig.getJsonFormatType());
        }
        // 思考强度：langchain4j 1.0.1 原生支持 reasoning_effort（OpenAiChatRequestParameters，字符串
        // 任意值透传）。off 与未配置一样不传（OpenAI 无显式关闭档位）；minimal/xhigh/自定义值
        // 原样透传，取值是否合法由目标模型决定（见 ChatModelConfig.THINKING_LEVEL_CANDIDATES 注释）
        String effort = modelConfig.getReasoningEffort();
        if (effort != null && !effort.isEmpty() && !"off".equalsIgnoreCase(effort)) {
            openAiChatModelBuilder.defaultRequestParameters(
                    OpenAiChatRequestParameters.builder().reasoningEffort(effort).build());
        }
        return openAiChatModelBuilder.build();
    }

    @Override
    public StreamingChatModel createChatStreamingModel(ChatModelConfig modelConfig) {
        OpenAiStreamingChatModel.OpenAiStreamingChatModelBuilder builder = OpenAiStreamingChatModel
                .builder().baseUrl(modelConfig.getBaseUrl()).modelName(modelConfig.getModelName())
                .apiKey(modelConfig.keyDecrypt()).temperature(modelConfig.getTemperature())
                .topP(modelConfig.getTopP()).timeout(Duration.ofSeconds(modelConfig.getTimeOut()))
                .logRequests(modelConfig.getLogRequests())
                .logResponses(modelConfig.getLogResponses());
        // 思考强度：与非流式一致，走 1.x 原生 reasoning_effort 请求参数；off 不传，
        // minimal/xhigh/自定义值原样透传
        String effort = modelConfig.getReasoningEffort();
        if (effort != null && !effort.isEmpty() && !"off".equalsIgnoreCase(effort)) {
            builder.defaultRequestParameters(
                    OpenAiChatRequestParameters.builder().reasoningEffort(effort).build());
        }
        return builder.build();
    }

    @Override
    public EmbeddingModel createEmbeddingModel(EmbeddingModelConfig embeddingModel) {
        return OpenAiEmbeddingModel.builder().baseUrl(embeddingModel.getBaseUrl())
                .apiKey(embeddingModel.getApiKey()).modelName(embeddingModel.getModelName())
                .maxRetries(embeddingModel.getMaxRetries())
                .logRequests(embeddingModel.getLogRequests())
                .logResponses(embeddingModel.getLogResponses()).build();
    }

    @Override
    public void afterPropertiesSet() {
        ModelProvider.add(PROVIDER, this);
    }
}
