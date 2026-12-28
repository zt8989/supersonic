package com.tencent.supersonic.headless.chat.e2e;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.common.e2e.E2eLlmFingerprints;
import com.tencent.supersonic.common.e2e.E2eLlmFixtureFile;
import com.tencent.supersonic.common.e2e.E2eRecordedInteraction;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.headless.chat.corrector.LLMSqlCorrector;
import com.tencent.supersonic.headless.chat.corrector.LLMPhysicalSqlCorrector;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.input.PromptTemplate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * §5 未覆盖调用点金样守护（Round C 复盘缺口 #3，headless/chat 侧两个 LLM 修正器）：
 *
 * 对 LLMSqlCorrector / LLMPhysicalSqlCorrector：
 * 1. 用修正器真实注册的 ChatApp prompt 模板（ChatAppManager），按修正器同款方式
 *    （PromptTemplate {{question}}/{{schema}}/{{sql}} 替换）构建 prompt，断言与
 *    fixtures/llm/rec-*.json 金样记录的请求全文【逐字一致】；
 *    （AiServices 会在运行时把 "You must answer strictly…" 结构化输出后缀追加到 prompt 末尾，
 *    指纹归一口径截断该后缀——本断言只对核心 prompt，与录制/回放两侧口径一致）
 * 2. 用 Java 归一口径重算指纹断言一致（与 synth_call_site_goldens.py 双实现互验）；
 * 3. 断言金样响应可被 AiServices 结构化输出解析为 {opinion, sql}（NEGATIVE 才触发改写，
 *    POSITIVE 即修正器 no-op，e2e 期望确定性行为）。
 *
 * 代表值与 scripts/e2e/fixtures/synth_call_site_goldens.py 逐字同步（漂移被 1 钉住）。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CorrectorLlmCallSiteGoldenTest {

    private static final String CORRECT_QUESTION = "各公司名称的探测金额是多少";
    private static final String CORRECT_SCHEMA =
            "Metrics=[<探测金额 COMMENT '探测金额' AGGREGATE 'SUM'>],Dimensions=[<公司名称>]";
    private static final String CORRECT_S2SQL =
            "SELECT 公司名称, SUM(探测金额) FROM `E2E join 探测数据集` "
                    + "GROUP BY 公司名称 LIMIT 200 OFFSET 0";
    private static final String CORRECT_QUERY_SQL =
            "SELECT company_name, SUM(probe_amount) AS probe_amount FROM t_6 "
                    + "GROUP BY company_name LIMIT 200 OFFSET 0";

    private final ObjectMapper mapper =
            new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private Path fixturesDir;

    @BeforeAll
    void locate() {
        // maven 单测工作目录 = headless/chat/，仓库根在其上级两级
        Path candidate = Paths.get("..", "..", "scripts", "e2e", "fixtures", "llm").normalize();
        assumeTrue(Files.isDirectory(candidate),
                "金样目录不存在（" + candidate + "），跳过调用点金样校验");
        fixturesDir = candidate.toAbsolutePath().normalize();
    }

    private ChatApp registeredApp(String appKey, Runnable registrar) {
        registrar.run();
        return ChatAppManager.getApp(appKey)
                .orElseThrow(() -> new IllegalStateException("ChatApp 未注册: " + appKey));
    }

    private E2eRecordedInteraction soleRecord(String scenarioFile) throws Exception {
        E2eLlmFixtureFile file =
                mapper.readValue(fixturesDir.resolve(scenarioFile).toFile(),
                        E2eLlmFixtureFile.class);
        assertNotNull(file.getRecords(), scenarioFile + " 无 records");
        assertEquals(1, file.getRecords().size(), scenarioFile + " 应恰有一条金样记录");
        E2eRecordedInteraction record = file.getRecords().get(0);
        assertNotNull(record.getMessages(), scenarioFile + " 缺请求摘要");
        assertTrue(!record.getMessages().isEmpty(), scenarioFile + " 缺消息");
        return record;
    }

    /** 金样响应可解析为 {opinion, sql} 结构化输出（AiServices SemanticSql/PhysicalSql 形态）。 */
    private static void assertOpinionContract(E2eRecordedInteraction record, String name) {
        String text = record.getResponse().getText();
        assertTrue(text != null && !text.isBlank(), name + " 响应不应为空");
        assertTrue(text.contains("opinion"), name + " 响应应含 opinion 字段: " + text);
        // AiServices 结构化解析按 JSON 反序列化：宽松断言可解析出 opinion 取值
        String normalized = text.trim();
        assertTrue(normalized.startsWith("{") && normalized.endsWith("}"),
                name + " 响应应为 JSON 对象形态: " + text);
        assertTrue(normalized.matches("(?s).*\"opinion\"\\s*:\\s*\"(POSITIVE|NEGATIVE)\".*"),
                name + " opinion 取值应为 POSITIVE/NEGATIVE: " + text);
    }

    @Test
    void llmSqlCorrectorPromptFingerprintAndContract() throws Exception {
        ChatApp app = registeredApp(LLMSqlCorrector.APP_KEY, LLMSqlCorrector::new);
        Map<String, Object> variables = new HashMap<>();
        variables.put("question", CORRECT_QUESTION);
        variables.put("schema", CORRECT_SCHEMA);
        variables.put("sql", CORRECT_S2SQL);
        String prompt = PromptTemplate.from(app.getPrompt()).apply(variables).text();

        E2eRecordedInteraction record = soleRecord("rec-llm-sql-corrector.json");
        assertEquals(prompt, record.getMessages().get(0).getText(),
                "LLMSqlCorrector prompt 与金样全文漂移");
        assertEquals(E2eLlmFingerprints.fingerprint(List.of(UserMessage.from(prompt))),
                record.getFingerprint(), "LLMSqlCorrector 指纹与 Java 归一口径不一致");
        assertOpinionContract(record, "LLMSqlCorrector");
    }

    @Test
    void llmPhysicalSqlCorrectorPromptFingerprintAndContract() throws Exception {
        ChatApp app = registeredApp(LLMPhysicalSqlCorrector.APP_KEY,
                LLMPhysicalSqlCorrector::new);
        Map<String, Object> variables = new HashMap<>();
        variables.put("question", CORRECT_QUESTION);
        variables.put("sql", CORRECT_QUERY_SQL);
        String prompt = PromptTemplate.from(app.getPrompt()).apply(variables).text();

        E2eRecordedInteraction record = soleRecord("rec-llm-physical-sql-corrector.json");
        assertEquals(prompt, record.getMessages().get(0).getText(),
                "LLMPhysicalSqlCorrector prompt 与金样全文漂移");
        assertEquals(E2eLlmFingerprints.fingerprint(List.of(UserMessage.from(prompt))),
                record.getFingerprint(), "LLMPhysicalSqlCorrector 指纹与 Java 归一口径不一致");
        assertOpinionContract(record, "LLMPhysicalSqlCorrector");
    }

    @Test
    void goldenPromptsTriggerCorrectorMarkersForMockRouting() {
        // 与 s2sql_mock.py 的调用点分流标记对齐：修正器 prompt 必含 #InputSQL:/#OriginalSQL:，
        // live+mock 模式下由此命中 opinion JSON 应答分支
        ChatApp sqlApp = registeredApp(LLMSqlCorrector.APP_KEY, LLMSqlCorrector::new);
        assertTrue(sqlApp.getPrompt().contains("#InputSQL:"),
                "LLMSqlCorrector 模板应含 #InputSQL: 标记（mock 分流依据）");
        ChatApp physicalApp = registeredApp(LLMPhysicalSqlCorrector.APP_KEY,
                LLMPhysicalSqlCorrector::new);
        assertTrue(physicalApp.getPrompt().contains("#OriginalSQL:"),
                "LLMPhysicalSqlCorrector 模板应含 #OriginalSQL: 标记（mock 分流依据）");
    }
}
