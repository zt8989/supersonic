package com.tencent.supersonic.common.e2e;

/**
 * replay 模式金样未命中：快速失败，禁止静默回源真实大模型（owner 铁律）。 消息里必须能定位缺失的场景名/prompt 指纹，供验收侧补 record。
 */
public class E2eReplayMissingException extends RuntimeException {

    private final String scenario;
    private final String fingerprint;

    public E2eReplayMissingException(String message, String scenario, String fingerprint) {
        super(message);
        this.scenario = scenario;
        this.fingerprint = fingerprint;
    }

    public String getScenario() {
        return scenario;
    }

    public String getFingerprint() {
        return fingerprint;
    }
}
