package com.tencent.supersonic.common.e2e;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.List;

/**
 * 金样文件里的一条 LLM 交互（请求/响应对）。文件形态见
 * {@code scripts/e2e/fixtures/llm/*.json}：{@code {"scenario":..,"description":..,"records":[...]}}。
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class E2eRecordedInteraction {

    private String fingerprint;

    private String recordedAt;

    /** 金样来源（record=live 调用落盘；seed:s2-llm.log=从验收日志提取等） */
    private String source;

    /** 人类可读的请求摘要 [{role, text}]，诊断用，不参与匹配 */
    private List<MessageDigest> messages;

    /** langchain4j ChatMessageSerializer.messagesToJson 形态，诊断/二次校验用 */
    private String messagesJson;

    private ResponseSnapshot response;

    /** 流式分片形态（streaming 录制时记录的增量序列）；非流式为 null。replay 逐片回放 */
    private List<String> streamChunks;

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MessageDigest {

        private String role;

        private String text;
    }

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ResponseSnapshot {

        /** 模型原始输出文本（AiServices 的结构化解析直接消费该文本） */
        private String text;

        /** langchain4j ChatMessageSerializer.messageToJson(AiMessage) 形态；优先用它重建响应 */
        private String aiMessageJson;

        private String finishReason;

        private TokenUsageSnapshot tokenUsage;
    }

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TokenUsageSnapshot {

        private Integer inputTokenCount;

        private Integer outputTokenCount;

        private Integer totalTokenCount;
    }
}
