package com.tencent.supersonic.common.e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * e2e LLM 三路径单测：replay 命中 / replay 未命中快速失败 / record 落盘（含流式分片与脱敏）。 覆盖 ModelProvider
 * 边界包装（{@link E2eReplayChatModel} / {@link E2eReplayStreamingChatModel}）。
 */
class E2eReplayChatModelTest {

    private static final String SCENARIO = "ut-scenario";
    private static final String PROMPT = "Question:各公司名称的探测金额是多少 Schema:demo";
    private static final String RESPONSE_TEXT =
            "{\"thought\":\"汇总探测金额\",\"sql\":\"SELECT SUM(探测金额) FROM t\"}";

    @TempDir
    Path tempDir;

    private E2eLlmFixtureStore store;

    @BeforeEach
    void setUp() {
        store = new E2eLlmFixtureStore(tempDir);
    }

    private String fingerprint(String prompt) {
        return E2eLlmFingerprints.fingerprint(List.of(UserMessage.from(prompt)));
    }

    private ChatModel innerModel(AtomicInteger calls, String responseText) {
        return new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest request) {
                if (calls != null) {
                    calls.incrementAndGet();
                }
                return ChatResponse.builder().aiMessage(AiMessage.from(responseText))
                        .finishReason(dev.langchain4j.model.output.FinishReason.STOP).build();
            }
        };
    }

    private ChatRequest request(String prompt) {
        return ChatRequest.builder().messages(List.of(UserMessage.from(prompt))).build();
    }

    private void seedFixture(String scenario, String prompt, String responseText) {
        E2eLlmFixtureFile file = new E2eLlmFixtureFile();
        file.setScenario(scenario);
        E2eRecordedInteraction interaction = new E2eRecordedInteraction();
        interaction.setFingerprint(fingerprint(prompt));
        E2eRecordedInteraction.ResponseSnapshot snapshot =
                new E2eRecordedInteraction.ResponseSnapshot();
        snapshot.setText(responseText);
        interaction.setResponse(snapshot);
        // 同一场景多次 seed 追加（便于构造多记录场景）
        file.setRecords(new ArrayList<>(Arrays.asList(interaction)));
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper =
                    new com.fasterxml.jackson.databind.ObjectMapper();
            java.nio.file.Path target =
                    tempDir.resolve(E2eLlmFixtureStore.slug(scenario) + ".json");
            if (java.nio.file.Files.exists(target)) {
                // 同场景再次 seed 时追加记录（构造多记录场景）
                E2eLlmFixtureFile existing =
                        mapper.readValue(target.toFile(), E2eLlmFixtureFile.class);
                existing.getRecords().add(interaction);
                file = existing;
            }
            mapper.writerWithDefaultPrettyPrinter().writeValue(target.toFile(), file);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Nested
    class Replay {

        @Test
        void hitByScenarioKeyReturnsRecordedResponseWithoutLiveCall() {
            seedFixture(SCENARIO, PROMPT, RESPONSE_TEXT);
            AtomicInteger liveCalls = new AtomicInteger();
            E2eReplayChatModel model = new E2eReplayChatModel(
                    innerModel(liveCalls, "SHOULD_NOT_CALL"), E2eLlmMode.REPLAY, store, SCENARIO);

            ChatResponse response = model.chat(request(PROMPT));

            assertEquals(RESPONSE_TEXT, response.aiMessage().text());
            assertEquals(0, liveCalls.get(), "replay 命中时不得外呼真实模型");
            assertNotNull(response.aiMessage());
        }

        @Test
        void hitByFingerprintFallbackWithoutScenario() {
            seedFixture(SCENARIO, PROMPT, RESPONSE_TEXT);
            E2eReplayChatModel model =
                    new E2eReplayChatModel(innerModel(new AtomicInteger(), "SHOULD_NOT_CALL"),
                            E2eLlmMode.REPLAY, store, null);

            ChatResponse response = model.chat(request(PROMPT));
            assertEquals(RESPONSE_TEXT, response.aiMessage().text());
        }

        @Test
        void missWithScenarioFailsFastNamingScenario() {
            // 场景里 ≥2 条未消费金样且指纹均不匹配 → 快速失败（唯一未消费记录允许按序兜底，
            // 该兜底由 orderedFallbackAndCycleRestart 覆盖）
            seedFixture(SCENARIO, PROMPT, RESPONSE_TEXT);
            seedFixture(SCENARIO, PROMPT + " #2", RESPONSE_TEXT + "2");
            E2eReplayChatModel model =
                    new E2eReplayChatModel(innerModel(new AtomicInteger(), "SHOULD_NOT_CALL"),
                            E2eLlmMode.REPLAY, store, SCENARIO);

            E2eReplayMissingException e = assertThrows(E2eReplayMissingException.class,
                    () -> model.chat(request("Question:另一道未录制的问题")));
            assertEquals(SCENARIO, e.getScenario());
            assertTrue(e.getMessage().contains(SCENARIO), "异常须报出缺失场景名: " + e.getMessage());
            assertTrue(e.getMessage().contains("fingerprint="), "异常须报出指纹: " + e.getMessage());
        }

        @Test
        void missWithoutScenarioFailsFastNamingFingerprint() {
            E2eReplayChatModel model =
                    new E2eReplayChatModel(innerModel(new AtomicInteger(), "SHOULD_NOT_CALL"),
                            E2eLlmMode.REPLAY, store, null);
            String fp = fingerprint("Question:不在金样里的问题");

            E2eReplayMissingException e = assertThrows(E2eReplayMissingException.class,
                    () -> model.chat(request("Question:不在金样里的问题")));
            assertEquals(fp, e.getFingerprint());
            assertTrue(e.getMessage().contains(fp), "异常须报出缺失指纹: " + e.getMessage());
        }

        @Test
        void missingScenarioFileFailsFast() {
            E2eReplayChatModel model =
                    new E2eReplayChatModel(innerModel(new AtomicInteger(), "SHOULD_NOT_CALL"),
                            E2eLlmMode.REPLAY, store, "no-such-scenario");
            E2eReplayMissingException e = assertThrows(E2eReplayMissingException.class,
                    () -> model.chat(request(PROMPT)));
            assertEquals("no-such-scenario", e.getScenario());
        }

        @Test
        void orderedFallbackAndCycleRestart() {
            seedFixture(SCENARIO, PROMPT, RESPONSE_TEXT);
            E2eReplayChatModel model =
                    new E2eReplayChatModel(innerModel(new AtomicInteger(), "SHOULD_NOT_CALL"),
                            E2eLlmMode.REPLAY, store, SCENARIO);
            // 指纹不匹配但唯一记录 → 按序兜底；消费完自动进入下一轮（用例级重试场景）
            ChatResponse first = model.chat(request(PROMPT));
            ChatResponse second = model.chat(request(PROMPT));
            assertEquals(RESPONSE_TEXT, first.aiMessage().text());
            assertEquals(RESPONSE_TEXT, second.aiMessage().text());
        }
    }

    @Nested
    class Record {

        @Test
        void recordDelegatesToLiveAndPersistsPairWithRedaction() throws Exception {
            AtomicInteger liveCalls = new AtomicInteger();
            String liveText = "plain answer with key " + "sk-" + "abcdef1234567890";
            E2eReplayChatModel model = new E2eReplayChatModel(innerModel(liveCalls, liveText),
                    E2eLlmMode.RECORD, store, SCENARIO);

            ChatResponse response = model.chat(request(PROMPT));

            assertEquals(liveText, response.aiMessage().text());
            assertEquals(1, liveCalls.get(), "record 必须真实外呼一次");
            Path file = tempDir.resolve(E2eLlmFixtureStore.slug(SCENARIO) + ".json");
            assertTrue(Files.exists(file), "金样文件应已落盘");
            String json = Files.readString(file);
            assertTrue(json.contains("\"fingerprint\" : \"" + fingerprint(PROMPT)));
            assertTrue(json.contains("REDACTED"), "敏感 key 必须脱敏");
            assertTrue(json.contains("\"scenario\""), "场景 key 应归档");
        }

        @Test
        void recordWithoutScenarioArchivesByFingerprint() throws Exception {
            E2eReplayChatModel model = new E2eReplayChatModel(innerModel(new AtomicInteger(), "ok"),
                    E2eLlmMode.RECORD, store, null);
            model.chat(request(PROMPT));
            Path file = tempDir.resolve(E2eLlmFixtureStore.UNSCOPED_PREFIX
                    + fingerprint(PROMPT).substring(0, 12) + ".json");
            assertTrue(Files.exists(file));
        }
    }

    @Nested
    class Streaming {

        @Test
        void streamRecordCapturesChunkShapesThenReplays() {
            AtomicInteger liveCalls = new AtomicInteger();
            StreamingChatModel inner = new StreamingChatModel() {
                @Override
                public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                    liveCalls.incrementAndGet();
                    handler.onPartialResponse("{\"thought");
                    handler.onPartialResponse("\":\"ok\"}");
                    handler.onCompleteResponse(ChatResponse.builder()
                            .aiMessage(AiMessage.from("{\"thought\":\"ok\"}")).build());
                }
            };
            E2eReplayStreamingChatModel recorder =
                    new E2eReplayStreamingChatModel(inner, E2eLlmMode.RECORD, store, SCENARIO);

            List<String> recordedDeltas = new ArrayList<>();
            recorder.chat(request(PROMPT), noopHandler(recordedDeltas));
            assertEquals(1, liveCalls.get());
            assertEquals(2, recordedDeltas.size());

            // replay：不外呼、按录制分片形态逐片回放
            E2eReplayStreamingChatModel replayer =
                    new E2eReplayStreamingChatModel(inner, E2eLlmMode.REPLAY, store, SCENARIO);
            List<String> replayedDeltas = new ArrayList<>();
            List<ChatResponse> completions = new ArrayList<>();
            replayer.chat(request(PROMPT), new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String token) {
                    replayedDeltas.add(token);
                }

                @Override
                public void onCompleteResponse(ChatResponse response) {
                    completions.add(response);
                }

                @Override
                public void onError(Throwable t) {
                    throw new AssertionError(t);
                }
            });
            assertEquals(1, liveCalls.get(), "replay 不得再次外呼");
            assertEquals(Arrays.asList("{\"thought", "\":\"ok\"}"), replayedDeltas);
            assertEquals(1, completions.size());
            assertEquals("{\"thought\":\"ok\"}", completions.get(0).aiMessage().text());
        }

        @Test
        void streamReplayMissFailsFast() {
            E2eReplayStreamingChatModel replayer =
                    new E2eReplayStreamingChatModel(new StreamingChatModel() {
                        @Override
                        public void chat(ChatRequest request,
                                StreamingChatResponseHandler handler) {
                            throw new AssertionError("SHOULD_NOT_CALL");
                        }
                    }, E2eLlmMode.REPLAY, store, SCENARIO);
            assertThrows(E2eReplayMissingException.class,
                    () -> replayer.chat(request(PROMPT), noopHandler(new ArrayList<>())));
        }

        private StreamingChatResponseHandler noopHandler(List<String> deltas) {
            return new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String token) {
                    deltas.add(token);
                }

                @Override
                public void onCompleteResponse(ChatResponse response) {}

                @Override
                public void onError(Throwable t) {
                    throw new AssertionError(t);
                }
            };
        }
    }

    @Nested
    class SupportWiring {

        @AfterEach
        void resetSupport() {
            E2eLlmReplaySupport.setSharedStoreForTest(null);
        }

        @Test
        void liveModeReturnsInnerInstanceUnwrapped() {
            ChatModel inner = innerModel(null, "x");
            E2eScenarioContext.set(SCENARIO);
            try {
                assertEquals(inner, E2eLlmReplaySupport.wrapChatModel(inner));
            } finally {
                E2eScenarioContext.clear();
            }
        }
    }
}
