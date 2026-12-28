package com.tencent.supersonic.common.e2e;

/**
 * e2e 验收 LLM 调用模式（owner 决议：验收不再调真实大模型）。
 *
 * <ul>
 * <li>{@link #LIVE}：默认值，行为与历史一致，直连真实/网关大模型；</li>
 * <li>{@link #RECORD}：live 调用的同时把请求/响应对落盘金样（fixtures），供后续 replay；</li>
 * <li>{@link #REPLAY}：不外呼任何大模型——按「场景 key（X-E2E-Scenario 透传）→ 归一化 prompt
 * 指纹」匹配金样直接回放；未命中快速失败（{@link E2eReplayMissingException}），禁止静默回源。</li>
 * </ul>
 *
 * 配置：{@code s2.e2e.llm.mode}（见 {@link E2eLlmProperties}），默认 live。
 */
public enum E2eLlmMode {

    LIVE, RECORD, REPLAY;

    public static final String CONFIG_KEY = "s2.e2e.llm.mode";

    /** 非法/空值一律回退 LIVE（该开关只服务于验收，不允许因配置笔误影响生产链路） */
    public static E2eLlmMode fromString(String value) {
        if (value == null || value.isBlank()) {
            return LIVE;
        }
        try {
            return E2eLlmMode.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return LIVE;
        }
    }

    public boolean touchesGoldenFixtures() {
        return this == RECORD || this == REPLAY;
    }
}
