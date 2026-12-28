package com.tencent.supersonic.chat.server.e2e;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.common.e2e.E2eLlmFingerprints;
import com.tencent.supersonic.common.e2e.E2eLlmFixtureFile;
import com.tencent.supersonic.common.e2e.E2eLlmFixtureStore;
import com.tencent.supersonic.common.e2e.E2eLlmMode;
import com.tencent.supersonic.common.e2e.E2eReplayChatModel;
import com.tencent.supersonic.common.e2e.E2eReplayMissingException;
import com.tencent.supersonic.common.e2e.E2eRecordedInteraction;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.util.ChatAppManager;
import com.tencent.supersonic.chat.server.memory.MemoryReviewTask;
import com.tencent.supersonic.chat.server.processor.execute.DataInterpretProcessor;
import com.tencent.supersonic.chat.server.processor.parse.ErrorMsgRewriteProcessor;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.input.Prompt;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * §5 未覆盖调用点金样守护（Round C 复盘缺口 #3，chat/server 侧三调用点）：
 *
 * 对模板驱动的 DataInterpretProcessor / ErrorMsgRewriteProcessor / MemoryReviewTask：
 * 1. 用处理器真实注册的 ChatApp prompt 模板（ChatAppManager），按处理器同款应用方式
 *    （PromptTemplate {{var}} 替换 / String.format 顺序填充）构建 prompt，
 *    断言与 fixtures/llm/rec-*.json 金样记录的请求全文【逐字一致】——模板或代表值漂移即失败；
 * 2. 用 Java 归一口径（E2eLlmFingerprints）重算指纹，断言与金样 fingerprint 一致
 *    （与 synth_call_site_goldens.py 的 Python 归一实现双实现互验）；
 * 3. 断言金样响应满足各调用点的解析契约（可读文本 / OUTPUT_PATTERN 可解析）；
 * 4. 端到端 replay：E2eReplayChatModel 按 X-E2E-Scenario 场景 key 命中金样且不外呼；
 *    缺失场景快速失败（禁止静默回源）。
 *
 * 代表值与 scripts/e2e/fixtures/synth_call_site_goldens.py 逐字同步（漂移被 1 的全文断言钉住）。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ChatLlmCallSiteGoldenTest {

    private static final String DATA_INTERPRET_QUESTION = "哪位用户的消息最多?";
    private static final String DATA_INTERPRET_DATA = "user_name\tcount\n233151\t450\n886001\t120";

    private static final String REWRITE_QUESTION = "各公司名称的探测金额趋势";
    private static final String REWRITE_MESSAGE = "解析失败:无法将问题映射到任何已启用的数据集";

    private static final String MEMORY_QUESTION = "超音数总数是多少";
    private static final String MEMORY_SCHEMA =
            "Metrics=[<消息条数 COMMENT '一段时间内用户的消息条数' AGGREGATE 'COUNT'>],"
                    + "Dimensions=[<用户>,<数据日期>]";
    private static final String MEMORY_SIDE_INFO = "CurrentDate=[2026-12-28]";
    private static final String MEMORY_S2SQL =
            "SELECT COUNT(user_name) AS 消息总数 FROM `超音数数据集` "
                    + "WHERE imp_date >= '2026-11-26' LIMIT 1 OFFSET 0";

    /** 与 MemoryReviewTask.OUTPUT_PATTERN 同款（金样响应必须可被其解析落评审结果） */
    private static final Pattern MEMORY_OUTPUT_PATTERN =
            Pattern.compile("opinion=(.*),.*comment=(.*)");

    private final ObjectMapper mapper =
            new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private Path fixturesDir;

    @BeforeAll
    void locate() {
        // maven 单测工作目录 = chat/server/，仓库根在其上级两级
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

    private static String promptTextOf(E2eRecordedInteraction record) {
        return record.getMessages().get(0).getText();
    }

    private static String expectedFingerprint(String prompt) {
        return E2eLlmFingerprints.fingerprint(List.of(UserMessage.from(prompt)));
    }

    // ---- 1+2+3. DataInterpretProcessor：prompt 全文 / 指纹 / 响应契约 ----

    @Test
    void dataInterpretPromptFingerprintAndContract() throws Exception {
        ChatApp app = registeredApp(DataInterpretProcessor.APP_KEY, DataInterpretProcessor::new);
        Map<String, Object> variables = new HashMap<>();
        variables.put("question", DATA_INTERPRET_QUESTION);
        variables.put("data", DATA_INTERPRET_DATA);
        String prompt = PromptTemplate.from(app.getPrompt()).apply(variables).text();

        E2eRecordedInteraction record = soleRecord("rec-data-interpret.json");
        assertEquals(prompt, promptTextOf(record), "DataInterpret prompt 与金样全文漂移");
        assertEquals(expectedFingerprint(prompt), record.getFingerprint(),
                "DataInterpret 指纹与 Java 归一口径不一致");
        assertTrue(record.getResponse() != null
                        && record.getResponse().getText() != null
                        && !record.getResponse().getText().isBlank(),
                "DataInterpret 响应应为非空可读文本");
    }

    // ---- 1+2+3. ErrorMsgRewriteProcessor ----

    @Test
    void errorMsgRewritePromptFingerprintAndContract() throws Exception {
        ChatApp app = registeredApp(ErrorMsgRewriteProcessor.APP_KEY,
                ErrorMsgRewriteProcessor::new);
        Map<String, Object> variables = new HashMap<>();
        variables.put("user_question", REWRITE_QUESTION);
        variables.put("system_message", REWRITE_MESSAGE);
        variables.put("examples", "");
        String prompt = PromptTemplate.from(app.getPrompt()).apply(variables).text();

        E2eRecordedInteraction record = soleRecord("rec-error-msg-rewrite.json");
        assertEquals(prompt, promptTextOf(record), "ErrorMsgRewrite prompt 与金样全文漂移");
        assertEquals(expectedFingerprint(prompt), record.getFingerprint(),
                "ErrorMsgRewrite 指纹与 Java 归一口径不一致");
        assertTrue(record.getResponse() != null
                        && record.getResponse().getText() != null
                        && !record.getResponse().getText().isBlank(),
                "ErrorMsgRewrite 响应应为非空引导文本");
    }

    // ---- 1+2+3. MemoryReviewTask（String.format 填充 + OUTPUT_PATTERN 契约） ----

    @Test
    void memoryReviewPromptFingerprintAndContract() throws Exception {
        E2eRecordedInteraction record = soleRecord("rec-memory-review.json");
        String prompt = memoryReviewPrompt();
        assertEquals(prompt, promptTextOf(record), "MemoryReview prompt 与金样全文漂移");
        assertEquals(expectedFingerprint(prompt), record.getFingerprint(),
                "MemoryReview 指纹与 Java 归一口径不一致");
        Matcher matcher = MEMORY_OUTPUT_PATTERN.matcher(record.getResponse().getText());
        assertTrue(matcher.find(),
                "MemoryReview 响应必须满足 OUTPUT_PATTERN: " + record.getResponse().getText());
    }

    // ---- 4. 端到端 replay：场景 key 命中（不外呼） + 缺失场景快速失败 ----

    @Test
    void replayResolvesByScenarioKeyWithoutOutboundCall() throws Exception {
        E2eRecordedInteraction record = soleRecord("rec-memory-review.json");
        E2eLlmFixtureStore store = new E2eLlmFixtureStore(fixturesDir);
        E2eReplayChatModel model = new E2eReplayChatModel(bannedModel(), E2eLlmMode.REPLAY,
                store, "rec-memory-review");
        ChatResponse response = model.chat(ChatRequest.builder()
                .messages(List.of(UserMessage.from(promptTextOf(record))))
                .build());
        assertEquals(record.getResponse().getText(), response.aiMessage().text(),
                "场景 key replay 应逐字回放金样响应");
    }

    @Test
    void replayMissingScenarioFailsFast() {
        E2eLlmFixtureStore store = new E2eLlmFixtureStore(fixturesDir);
        E2eReplayChatModel model = new E2eReplayChatModel(bannedModel(), E2eLlmMode.REPLAY,
                store, "no-such-call-site-scenario");
        assertThrows(E2eReplayMissingException.class, () -> model.chat(ChatRequest.builder()
                .messages(List.of(UserMessage.from("any prompt")))
                .build()), "未命中金样必须快速失败，禁止静默回源真实大模型");
    }

    // ---- helpers ----

    private String memoryReviewPrompt() {
        ChatApp app = registeredApp(MemoryReviewTask.APP_KEY, MemoryReviewTask::new);
        return PromptTemplate.from(String.format(app.getPrompt(), MEMORY_QUESTION,
                MEMORY_SCHEMA, MEMORY_SIDE_INFO, MEMORY_S2SQL)).apply(Map.of()).text();
    }

    private ChatModel bannedModel() {
        return new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                throw new AssertionError("replay 命中金样时不得外呼真实模型");
            }
        };
    }
}
