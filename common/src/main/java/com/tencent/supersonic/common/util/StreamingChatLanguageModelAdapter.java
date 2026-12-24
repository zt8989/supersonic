package com.tencent.supersonic.common.util;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 把流式大模型（{@link StreamingChatLanguageModel}）适配成同步 {@link ChatLanguageModel}，
 * 并把超时语义从「整个请求一刀切」改为「空闲超时」：
 *
 * <ul>
 * <li>请求发出后 {@code firstChunkTimeoutMs} 内没有收到第一个数据块 → 超时（行为等同旧的整体超时）；</li>
 * <li>收到第一个块后不再按总时长计时，而是「从最后一次收到数据开始计时」：相邻数据块间隔 ≤ {@code idleTimeoutMs} 就一直等，间隔超过
 * {@code idleTimeoutMs}（断流）才算超时；</li>
 * <li>超时后标记取消、丢弃后续数据块并抛出 {@link TimeoutException}，供上层沿用已有的超时反馈机制 （{@link ExceptionUtils#isTimeout}
 * 按消息措辞识别超时）落 FAILED 终态。</li>
 * </ul>
 *
 * <p>
 * 聚合所有数据块还原完整回复，行为与同步版等价。langchain4j 0.36.2 的流式模型没有暴露底层 HTTP 连接的取消句柄（openai4j ResponseHandle
 * 未透出），因此取消是尽力而为：停止等待、忽略后续回调， 底层连接在服务端流结束后由 HTTP 客户端自行回收。
 * </p>
 *
 * <p>
 * 所有请求态都保存在每次调用新建的 {@link CallState} 里，实例本身无状态，可并发使用 （self-consistency 多路并发调用同一适配器）。
 * </p>
 */
@Slf4j
public class StreamingChatLanguageModelAdapter implements ChatLanguageModel {

    private final StreamingChatLanguageModel streamingModel;
    private final long firstChunkTimeoutMs;
    private final long idleTimeoutMs;
    /** 流式阶段回调（首包/增量/完成/失败，如向前端转发标准事件），可为 null */
    private final StreamingCallback callback;

    /**
     * 流式阶段回调：把 langchain4j 的数据块事件转发给上层（如 SSE 标准事件流）。 langchain4j 0.36.2
     * 只透出正文增量（delta.content），reasoning_content 不可见， 因此上层据此只能产生 message_* 事件；thinking_* 事件由上层在拿到
     * provider 推理信号时另行触发。
     */
    public interface StreamingCallback {
        /** 第一个数据块到达（message_start 信号） */
        default void onFirstChunk(String token) {}

        /** 每个数据块到达（含第一个，message_delta 信号） */
        default void onChunk(String token) {}

        /** 流正常结束（message_end 信号） */
        default void onCompleted() {}

        /** 流异常结束（error 信号） */
        default void onError(Throwable t) {}
    }

    public StreamingChatLanguageModelAdapter(StreamingChatLanguageModel streamingModel,
            long firstChunkTimeoutMs, long idleTimeoutMs, StreamingCallback callback) {
        this.streamingModel = streamingModel;
        this.firstChunkTimeoutMs = firstChunkTimeoutMs;
        this.idleTimeoutMs = idleTimeoutMs;
        this.callback = callback;
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages) {
        CallState state = new CallState();
        streamingModel.generate(messages, new StreamingResponseHandler<AiMessage>() {
            @Override
            public void onNext(String token) {
                if (state.cancelled.get()) {
                    return;
                }
                if (state.firstChunkFired.compareAndSet(false, true) && callback != null) {
                    safeCallback(() -> callback.onFirstChunk(token));
                }
                if (callback != null) {
                    safeCallback(() -> callback.onChunk(token));
                }
                state.aggregate.append(token);
                state.lastActivityAt = System.currentTimeMillis();
                state.firstChunkReceived = true;
                wake(state);
            }

            @Override
            public void onComplete(Response<AiMessage> response) {
                if (state.cancelled.get()) {
                    return;
                }
                if (response != null && response.content() != null
                        && StringUtils.isNotBlank(response.content().text())) {
                    state.result.set(response);
                } else {
                    state.result.set(Response.from(AiMessage.from(state.aggregate.toString())));
                }
                if (callback != null) {
                    safeCallback(callback::onCompleted);
                }
                state.done = true;
                wake(state);
            }

            @Override
            public void onError(Throwable t) {
                if (state.cancelled.get()) {
                    return;
                }
                log.warn("streaming model error: {}", t.getMessage());
                state.error.set(t);
                if (callback != null) {
                    safeCallback(() -> callback.onError(t));
                }
                state.done = true;
                wake(state);
            }
        });

        try {
            awaitResult(state);
        } catch (TimeoutException e) {
            // 消息直接放在最外层，方便上层把真实原因展示给用户；cause 里保留 TimeoutException 类型，
            // ExceptionUtils.isTimeout 能识别
            throw new RuntimeException(e.getMessage(), e);
        }
        Throwable failure = state.error.get();
        if (failure != null) {
            throw new RuntimeException("streaming model call failed: " + failure.getMessage(),
                    failure);
        }
        Response<AiMessage> response = state.result.get();
        if (response == null || response.content() == null) {
            return Response.from(AiMessage.from(state.aggregate.toString()));
        }
        return response;
    }

    private void safeCallback(Runnable r) {
        try {
            r.run();
        } catch (Exception e) {
            log.warn("streaming callback failed", e);
        }
    }

    /** 阻塞等待流结束；按首包/空闲超时语义计时，超时抛 TimeoutException 并尽力取消流。 */
    private void awaitResult(CallState state) throws TimeoutException {
        long startAt = System.currentTimeMillis();
        synchronized (state.lock) {
            while (!state.done) {
                long deadline = state.firstChunkReceived ? state.lastActivityAt + idleTimeoutMs
                        : startAt + firstChunkTimeoutMs;
                long waitMs = deadline - System.currentTimeMillis();
                if (waitMs <= 0) {
                    state.cancelled.set(true);
                    state.done = true;
                    throw buildTimeoutException(state.firstChunkReceived, startAt);
                }
                try {
                    state.lock.wait(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    state.cancelled.set(true);
                    state.done = true;
                    throw new RuntimeException("waiting for streaming response interrupted", e);
                }
            }
        }
    }

    private TimeoutException buildTimeoutException(boolean firstChunkReceived, long startAt) {
        long elapsedSec = Math.max(1, (System.currentTimeMillis() - startAt) / 1000);
        String kind =
                firstChunkReceived ? String.format("大模型流式响应空闲超时（超过 %ds 未收到新数据，已取消等待）", elapsedSec)
                        : String.format("等待大模型第一个数据块超时（%ds 未收到任何流式输出，已取消等待）", elapsedSec);
        // 消息包含 timeout 措辞，保证 ExceptionUtils.isTimeout 能识别为超时类失败
        return new TimeoutException(kind + " (stream timeout)");
    }

    private void wake(CallState state) {
        synchronized (state.lock) {
            state.lock.notifyAll();
        }
    }

    /** 每次调用的独立状态：聚合文本、首包标记、活动时间与终态信号。 */
    private static class CallState {
        final Object lock = new Object();
        final StringBuilder aggregate = new StringBuilder();
        final AtomicBoolean firstChunkFired = new AtomicBoolean(false);
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicReference<Response<AiMessage>> result = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        volatile boolean done;
        volatile boolean firstChunkReceived;
        volatile long lastActivityAt;
    }
}
