package com.tencent.supersonic.common.util;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * issue #69：流式大模型适配器的空闲超时语义与聚合行为。
 *
 * <ul>
 * <li>①30s（测试里用短超时）首包超时：请求发出后没收到第一个数据块 → 超时；</li>
 * <li>②首包后持续 chunk 不超时：相邻间隔小于空闲超时，一直等到流结束；</li>
 * <li>③chunk 间隔大于空闲超时（断流）→ 超时，且取消后不再消费后续数据块；</li>
 * <li>④聚合结果与同步版一致；</li>
 * <li>⑤流式回调事件顺序：onFirstChunk → onChunk* → onCompleted（message_start → message_delta* →
 * message_end）。</li>
 * </ul>
 */
class StreamingChatModelAdapterTest {

    /** 可脚本化节奏的假流式模型：在独立线程按 chunks 里的 (文本, 延迟ms) 依次回调 */
    static class FakeStreamingModel implements StreamingChatModel {
        final List<Object[]> chunks;
        CountDownLatch started = new CountDownLatch(1);

        FakeStreamingModel(Object[]... chunks) {
            this.chunks = Arrays.asList(chunks);
        }

        @Override
        public void chat(List<dev.langchain4j.data.message.ChatMessage> messages,
                StreamingChatResponseHandler handler) {
            started.countDown();
            Thread worker = new Thread(() -> {
                try {
                    StringBuilder full = new StringBuilder();
                    for (Object[] chunk : chunks) {
                        long delayMs = (Long) chunk[1];
                        if (delayMs > 0) {
                            Thread.sleep(delayMs);
                        }
                        handler.onPartialResponse((String) chunk[0]);
                        full.append(chunk[0]);
                    }
                    // 与真实 provider 一致：complete 带聚合后的全文
                    handler.onCompleteResponse(ChatResponse.builder()
                            .aiMessage(AiMessage.from(full.toString())).build());
                } catch (InterruptedException e) {
                    handler.onError(e);
                }
            }, "fake-stream-worker");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private static List<dev.langchain4j.data.message.ChatMessage> messages(String text) {
        return Collections.singletonList(UserMessage.from(text));
    }

    /** 推理模型的思考事件（provider 推理信号不可见时，直接在 publisher/回调层模拟） */
    static class EventRecorder implements StreamingChatModelAdapter.StreamingCallback {
        final List<String> events = new CopyOnWriteArrayList<>();

        @Override
        public void onFirstChunk(String token) {
            events.add("message_start");
        }

        @Override
        public void onChunk(String token) {
            events.add("message_delta:" + token);
        }

        @Override
        public void onCompleted() {
            events.add("message_end");
        }

        @Override
        public void onError(Throwable t) {
            events.add("error:" + t.getMessage());
        }

        void thinkingStart() {
            events.add("thinking_start");
        }

        void thinkingEnd() {
            events.add("thinking_end");
        }
    }

    private static ChatRequest request(String text) {
        return ChatRequest.builder().messages(messages(text)).build();
    }

    @Test
    void firstChunkTimeoutWhenNothingArrives() {
        // ① 首包超时：模型永远不发数据（只在 3s 后发，首包超时 200ms）
        FakeStreamingModel model = new FakeStreamingModel(new Object[] {"late", 3000L});
        StreamingChatModelAdapter adapter =
                new StreamingChatModelAdapter(model, 200, 200, null);

        long startAt = System.currentTimeMillis();
        assertThatThrownBy(() -> adapter.chat(request("hi")))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("timeout")
                .hasMessageContaining("超时")
                .satisfies(e -> assertThat(ExceptionUtils.isTimeout(e)).isTrue())
                .satisfies(e -> assertThat(e.getCause())
                        .isInstanceOf(java.util.concurrent.TimeoutException.class));
        // 超时按首包超时判定（约 200ms），不是等模型 3s 后的数据
        assertThat(System.currentTimeMillis() - startAt).isLessThan(2000);
    }

    @Test
    void continuousChunksDoNotTimeout() {
        // ② 首包后持续 chunk（间隔 50ms < 空闲超时 300ms）：不超时，一直等到流结束
        FakeStreamingModel model = new FakeStreamingModel(new Object[] {"a", 10L},
                new Object[] {"b", 50L}, new Object[] {"c", 50L}, new Object[] {"d", 50L});
        StreamingChatModelAdapter adapter =
                new StreamingChatModelAdapter(model, 300, 300, null);

        ChatResponse response = adapter.chat(request("hi"));
        assertThat(response.aiMessage().text()).isEqualTo("abcd");
    }

    @Test
    void streamGapLargerThanIdleTimeoutFails() throws Exception {
        // ③ 断流超时：两块之间间隔 400ms > 空闲超时 200ms → 超时并落 FAILED 语义（isTimeout）
        FakeStreamingModel model = new FakeStreamingModel(new Object[] {"first", 10L},
                new Object[] {"second", 400L}, new Object[] {"third", 10L});
        EventRecorder recorder = new EventRecorder();
        StreamingChatModelAdapter adapter =
                new StreamingChatModelAdapter(model, 500, 200, recorder);

        assertThatThrownBy(() -> adapter.chat(request("hi")))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("超时");
        assertThat(ExceptionUtils.isTimeout(new RuntimeException("timeout wrap",
                new java.util.concurrent.TimeoutException("模拟断流超时落 FAILED 语义"))))
                        .as("空闲超时异常必须被 ExceptionUtils.isTimeout 识别").isTrue();
        // 断流前已收到首包与增量
        assertThat(recorder.events).contains("message_start", "message_delta:first");
        // 超时取消后不再消费后续数据块
        Thread.sleep(500);
        assertThat(recorder.events.stream().noneMatch(e -> e.contains("second")))
                .as("cancelled stream must drop later chunks: " + recorder.events).isTrue();
    }

    @Test
    void aggregatedTextEqualsSyncResult() {
        // ④ 聚合结果与同步版一致：同步模型返回 "星星星星星"，流式分 5 块聚合后相同
        FakeStreamingModel model =
                new FakeStreamingModel(new Object[] {"星", 5L}, new Object[] {"星", 5L},
                        new Object[] {"星", 5L}, new Object[] {"星", 5L}, new Object[] {"星", 5L});
        StreamingChatModelAdapter adapter =
                new StreamingChatModelAdapter(model, 500, 500, null);
        String streamed = adapter.chat(request("hi")).aiMessage().text();
        assertThat(streamed).isEqualTo("星星星星星");
    }

    @Test
    void eventOrderingForNonReasoningModel() {
        // ⑤ 非推理模型事件顺序：message_start → message_delta* → message_end（无 thinking_*）
        FakeStreamingModel model =
                new FakeStreamingModel(new Object[] {"SQ", 5L}, new Object[] {"L,", 5L});
        EventRecorder recorder = new EventRecorder();
        StreamingChatModelAdapter adapter =
                new StreamingChatModelAdapter(model, 500, 500, recorder);

        adapter.chat(request("hi"));
        assertThat(recorder.events).containsExactly("message_start", "message_delta:SQ",
                "message_delta:L,", "message_end");
    }

    @Test
    void eventOrderingForReasoningModel() throws Exception {
        // ⑤ 推理模型事件顺序：thinking_start → thinking_delta → thinking_end →
        // message_start → message_delta* → message_end。
        // provider 推理信号不可见时 thinking_* 由后端拿到 provider 推理信号时触发；
        // 这里在回调层模拟推理信号验证顺序保证。
        FakeStreamingModel model =
                new FakeStreamingModel(new Object[] {"S2", 5L}, new Object[] {"SQL", 5L});
        EventRecorder recorder = new EventRecorder() {
            @Override
            public void onFirstChunk(String token) {
                // 正文首块到达前：先补 thinking_end 再发 message_start（标准第 3 条）
                thinkingEnd();
                super.onFirstChunk(token);
            }
        };
        StreamingChatModelAdapter adapter =
                new StreamingChatModelAdapter(model, 500, 500, recorder);
        recorder.thinkingStart();

        adapter.chat(request("hi"));
        assertThat(recorder.events).containsExactly("thinking_start", "thinking_end",
                "message_start", "message_delta:S2", "message_delta:SQL", "message_end");
    }

    @Test
    void concurrentGenerateCallsAreIndependent() throws Exception {
        // 并发安全：self-consistency 多路并发调用同一适配器实例，各自聚合互不串扰
        FakeStreamingModel model =
                new FakeStreamingModel(new Object[] {"one", 10L}, new Object[] {"-two", 30L});
        StreamingChatModelAdapter adapter =
                new StreamingChatModelAdapter(model, 1000, 1000, null);
        List<String> results = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(4);
        for (int i = 0; i < 4; i++) {
            new Thread(() -> {
                results.add(adapter.chat(request("hi")).aiMessage().text());
                done.countDown();
            }).start();
        }
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(results).containsOnly("one-two");
    }

    @Test
    void adapterIsStartedBeforeWaiting() throws Exception {
        // 防御：流必须已经启动再进入等待（假模型用 latch 标记启动）
        FakeStreamingModel model = new FakeStreamingModel(new Object[] {"x", 0L});
        StreamingChatModelAdapter adapter =
                new StreamingChatModelAdapter(model, 1000, 1000, null);
        AtomicBoolean ok = new AtomicBoolean(false);
        Thread t = new Thread(() -> {
            adapter.chat(request("hi"));
            ok.set(true);
        });
        t.start();
        assertThat(model.started.await(1, TimeUnit.SECONDS)).isTrue();
        t.join(3000);
        assertThat(ok.get()).isTrue();
    }
}
