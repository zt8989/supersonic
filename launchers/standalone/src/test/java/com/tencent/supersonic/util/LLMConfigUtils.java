package com.tencent.supersonic.util;

import com.tencent.supersonic.common.pojo.ChatModelConfig;

public class LLMConfigUtils {
    public enum LLMType {
        OPENAI_GPT(false),
        OPENAI_MOONSHOT(false),
        OPENAI_DEEPSEEK(false),
        OPENAI_QWEN(false),
        OPENAI_GLM(false);


        public boolean isOllam;

        LLMType(boolean isOllam) {
            this.isOllam = isOllam;
        }
    }

    public static ChatModelConfig getLLMConfig(LLMType type) {
        String baseUrl;
        String apiKey = "";
        String modelName;
        double temperature = 0.0;

        switch (type) {
            case OPENAI_GPT:
            default:
                baseUrl = "https://api.openai.com/v1";
                apiKey = "REPLACE_WITH_YOUR_KEY";
                modelName = "gpt-4o";
                temperature = 0.0;
        }

        return ChatModelConfig.builder().provider("OPEN_AI").baseUrl(baseUrl).apiKey(apiKey)
                .modelName(modelName).temperature(temperature).timeOut(60000L).build();
    }
}
