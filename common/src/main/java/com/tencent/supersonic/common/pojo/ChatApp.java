package com.tencent.supersonic.common.pojo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.tencent.supersonic.common.pojo.enums.AppModule;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ChatApp implements Serializable {
    private String name;
    private String description;
    private String prompt;
    private boolean enable;
    private Integer chatModelId;
    /**
     * 思考强度（助理编辑页在选模型后选择，取值必须在该模型的 ChatModelConfig.thinkingLevels 内）。
     * 随 chatAppConfig 持久化于 s2_agent.chat_model_config JSON，无需新增表列。
     */
    private String thinkingLevel;
    @JsonIgnore
    private ChatModelConfig chatModelConfig;
    @JsonIgnore
    private AppModule appModule;
}
