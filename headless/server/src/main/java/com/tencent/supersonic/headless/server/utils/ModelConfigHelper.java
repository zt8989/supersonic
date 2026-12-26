package com.tencent.supersonic.headless.server.utils;

import com.tencent.supersonic.common.config.ChatModel;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.ChatModelConfig;
import com.tencent.supersonic.common.pojo.exception.InvalidArgumentException;
import com.tencent.supersonic.common.service.ChatModelService;
import com.tencent.supersonic.common.util.ContextUtils;
import dev.langchain4j.provider.ModelProvider;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.Objects;

@Slf4j
public class ModelConfigHelper {
    public static boolean testConnection(ChatModelConfig modelConfig) {
        try {
            if (modelConfig == null || StringUtils.isBlank(modelConfig.getBaseUrl())) {
                return false;
            }
            dev.langchain4j.model.chat.ChatModel chatLanguageModel =
                    ModelProvider.getChatModel(modelConfig);
            String response = chatLanguageModel.chat("Hi there");
            return StringUtils.isNotEmpty(response) ? true : false;
        } catch (Exception e) {
            log.warn("connect to llm failed:", e);
            throw new InvalidArgumentException(e.getMessage());
        }
    }

    public static ChatModelConfig getChatModelConfig(ChatApp chatApp) {
        ChatModelService chatModelService = ContextUtils.getBean(ChatModelService.class);
        ChatModel chatModel = chatModelService.getChatModel(chatApp.getChatModelId());
        if (Objects.isNull(chatModel)) {
            return null;
        }

        // 把助理选择的思考强度注入配置（克隆，不污染缓存对象），供 ModelProvider 创建模型时透传
        return ModelProvider.applyThinkingLevel(chatModel.getConfig(), chatApp.getThinkingLevel());
    }
}
