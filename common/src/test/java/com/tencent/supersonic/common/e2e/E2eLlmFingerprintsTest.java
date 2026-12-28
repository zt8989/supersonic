package com.tencent.supersonic.common.e2e;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 归一化 prompt 指纹规则测试。规则与 scripts/e2e/fixtures/build_llm_golden_from_logs.py 严格一致， 两侧任一改动需同步并跑
 * {@link E2eGoldenFixtureConsistencyTest}。
 */
class E2eLlmFingerprintsTest {

    private static final String CORE_PROMPT = "#Role: You are a data analyst.\n"
            + "#Query: Question:各公司名称的探测金额是多少,\n" + "SideInfo:CurrentDate=[2026-12-26]\n";

    @Test
    void normalizeCollapsesWhitespace() {
        assertEquals("#Query: Question:A, SideInfo: B",
                E2eLlmFingerprints.normalize("#Query:   Question:A,\n\nSideInfo:\t B  \n"));
    }

    @Test
    void normalizeReplacesIsoDates() {
        assertEquals("CurrentDate=[#D#]", E2eLlmFingerprints.normalize("CurrentDate=[2026-12-26]"));
        // 验收日期漂移（CurrentDate 等运行日期）不得改变指纹
        assertEquals(E2eLlmFingerprints.normalize("CurrentDate=[2026-12-26]"),
                E2eLlmFingerprints.normalize("CurrentDate=[2027-01-05]"));
        assertEquals(E2eLlmFingerprints.normalize("d=2026-12-26"),
                E2eLlmFingerprints.normalize("d=2027-01-05"));
        // 日期之外的差异仍然区分
        assertNotEquals(E2eLlmFingerprints.normalize("d=2026-12-26"),
                E2eLlmFingerprints.normalize("e=2026-12-26"));
    }

    @Test
    void normalizeCutsLangchain4jFormatInstructions() {
        String boundaryPrompt =
                CORE_PROMPT + "\nYou must answer strictly in the following JSON format: "
                        + "{\"thought\": \"thought or remarks\", \"sql\": \"sql to generate\"}";
        String normalized = E2eLlmFingerprints.normalize(boundaryPrompt);
        assertTrue(normalized.startsWith("#Role: You are a data analyst."));
        // 格式说明被截断后，与离线脚本基于核心 prompt 计算的归一化形态一致
        assertEquals(E2eLlmFingerprints.normalize(CORE_PROMPT), normalized);
    }

    @Test
    void fingerprintStableAcrossRunsAndFormats() {
        String withSuffix =
                CORE_PROMPT + "\nYou must answer strictly in the following JSON format: {..}";
        String a = E2eLlmFingerprints.fingerprint(
                java.util.List.of(dev.langchain4j.data.message.UserMessage.from(withSuffix)));
        String b = E2eLlmFingerprints.fingerprint(
                java.util.List.of(dev.langchain4j.data.message.UserMessage.from(CORE_PROMPT)));
        assertEquals(a, b);
    }

    @Test
    void fingerprintChangesWithCoreContent() {
        String a = E2eLlmFingerprints.fingerprint(
                java.util.List.of(dev.langchain4j.data.message.UserMessage.from(CORE_PROMPT)));
        String b = E2eLlmFingerprints.fingerprint(java.util.List
                .of(dev.langchain4j.data.message.UserMessage.from(CORE_PROMPT + " X")));
        assertNotEquals(a, b);
    }

    @Test
    void sha256KnownVector() {
        // SHA-256("abc") 的公认向量，钉住哈希口径
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                E2eLlmFingerprints.sha256Hex("abc"));
    }

    @Test
    void slugSanitizesScenarioNames() {
        assertEquals("seed-各公司名称的探测金额是多少", E2eLlmFixtureStore.slug("seed-各公司名称的探测金额是多少"));
        assertEquals("a-b-c", E2eLlmFixtureStore.slug("a/b\\c"));
        assertEquals("x--y".replace("--", "-"), E2eLlmFixtureStore.slug("x  y"));
        assertEquals("default", E2eLlmFixtureStore.slug("///"));
    }

    @Nested
    class Redaction {

        @Test
        void redactsOpenAiStyleKeys() {
            String fakeKey = "sk-" + "abcdef1234567890";
            String fakeToken = "token" + "value" + "1234";
            assertEquals("apiKey=***REDACTED*** ok",
                    E2eLlmFixtureStore.redact("apiKey=" + fakeKey + " ok"));
            assertEquals("Authorization: Bearer ***REDACTED***",
                    E2eLlmFixtureStore.redact("Authorization: Bearer " + fakeToken));
            assertTrue(E2eLlmFixtureStore.redact("{\"apiKey\":\"" + fakeKey + "\"}")
                    .contains("***REDACTED***"));
            // 普通文本不受影响
            assertEquals("sql SELECT 1", E2eLlmFixtureStore.redact("sql SELECT 1"));
        }
    }
}
