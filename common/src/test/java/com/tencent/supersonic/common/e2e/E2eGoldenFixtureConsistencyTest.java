package com.tencent.supersonic.common.e2e;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 金样一致性守护：仓库内种子金样（scripts/e2e/fixtures/llm/seed-*.json，由 build_llm_golden_from_logs.py 生成）里的指纹，必须能被
 * Java 侧 {@link E2eLlmFingerprints} 逐字重算出来——钉住 Python/Java 归一化与哈希口径一致； 同时校验 aiMessageJson 能被
 * langchain4j 反序列化（replay 重建响应的前提）。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class E2eGoldenFixtureConsistencyTest {

    private Path fixturesDir;
    private final ObjectMapper mapper =
            new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    @BeforeAll
    void locate() {
        // maven 单测工作目录 = common/，仓库根在其上级
        Path candidate = Paths.get("..", "scripts", "e2e", "fixtures", "llm").normalize();
        assumeTrue(Files.isDirectory(candidate), "金样目录不存在（" + candidate + "），跳过一致性校验");
        fixturesDir = candidate;
    }

    private Stream<Path> seedFiles() throws IOException {
        try (Stream<Path> files = Files.list(fixturesDir)) {
            return files.filter(p -> p.getFileName().toString().startsWith("seed-")).sorted()
                    .collect(java.util.stream.Collectors.toList()).stream();
        }
    }

    @Test
    void seededFingerprintsRecomputeWithJavaNormalizer() throws IOException {
        List<Path> files = seedFiles().collect(java.util.stream.Collectors.toList());
        assertTrue(files.size() >= 5, "种子金样文件数量异常：" + files);
        int checked = 0;
        for (Path file : files) {
            E2eLlmFixtureFile fixture = mapper.readValue(file.toFile(), E2eLlmFixtureFile.class);
            assertTrue(fixture.getScenario() != null && fixture.getScenario().startsWith("seed-"),
                    file + " 应为种子金样");
            assertTrue(fixture.getRecords() != null && !fixture.getRecords().isEmpty(),
                    file + " 无记录");
            for (E2eRecordedInteraction record : fixture.getRecords()) {
                assertTrue(record.getMessages() != null && !record.getMessages().isEmpty(),
                        file + " 缺请求摘要");
                String prompt = record.getMessages().get(0).getText();
                String recomputed =
                        E2eLlmFingerprints.fingerprint(List.of(UserMessage.from(prompt)));
                assertEquals(record.getFingerprint(), recomputed,
                        file + " 指纹与 Java 归一化口径不一致（Python/Java 规则漂移）");
                checked++;
            }
        }
        assertTrue(checked >= 10, "种子金样记录数异常少：" + checked);
    }

    @Test
    void seededAiMessageJsonDeserializesForReplay() throws IOException {
        try (Stream<Path> files = seedFiles()) {
            for (Path file : (Iterable<Path>) files::iterator) {
                E2eLlmFixtureFile fixture =
                        mapper.readValue(file.toFile(), E2eLlmFixtureFile.class);
                for (E2eRecordedInteraction record : fixture.getRecords()) {
                    String json = record.getResponse().getAiMessageJson();
                    ChatMessage message = ChatMessageDeserializer.messageFromJson(json);
                    assertTrue(message instanceof AiMessage, file + " aiMessageJson 反序列化失败");
                    // 结构化输出链路消费的 thought/sql JSON 必须能从 text 中还原
                    String text = ((AiMessage) message).text();
                    assertTrue(text.contains("thought") && text.contains("sql"),
                            file + " 响应文本应含结构化 thought/sql");
                }
            }
        }
    }

    @Test
    void replayAgainstSeededFixtureEndToEnd() throws IOException {
        // 用最小闭环验证：真实读取一个种子金样 → E2eReplayChatModel 按“无场景 key + 指纹”命中
        Path anySeed;
        try (Stream<Path> files = seedFiles()) {
            anySeed = files.findFirst().orElseThrow(() -> new IllegalStateException("无种子金样"));
        }
        E2eLlmFixtureFile fixture = mapper.readValue(anySeed.toFile(), E2eLlmFixtureFile.class);
        E2eRecordedInteraction record = fixture.getRecords().get(0);
        E2eLlmFixtureStore store = new E2eLlmFixtureStore(fixturesDir.toAbsolutePath());
        E2eReplayChatModel model = new E2eReplayChatModel(new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                throw new AssertionError("replay 命中种子金样时不得外呼真实模型");
            }
        }, E2eLlmMode.REPLAY, store, null);
        ChatResponse response = model.chat(ChatRequest.builder()
                .messages(List.of(UserMessage.from(record.getMessages().get(0).getText())))
                .build());
        assertEquals(record.getResponse().getText(), response.aiMessage().text());
    }
}
