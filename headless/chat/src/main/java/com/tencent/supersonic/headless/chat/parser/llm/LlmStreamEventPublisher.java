package com.tencent.supersonic.headless.chat.parser.llm;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 大模型流式标准事件的发布/订阅（issue #69）：解析链路里的大模型流式阶段从这里派发标准事件， chat/server 的 SSE 通道订阅后转发给前端。
 *
 * <p>
 * 事件标准（与前端 chat-sdk 共用同一份定义，见 README「大模型流式事件标准」）： thinking_start / thinking_delta / thinking_end /
 * message_start / message_delta / message_end / error。 langchain4j 0.36.2 只透出正文增量，reasoning_content
 * 不可见，因此解析链路目前只产生 message_* 与 error 事件；thinking_* 接口保留，后端拿到 provider 推理信号时触发。
 * </p>
 *
 * <p>
 * 按 questionId 关联：SSE 端点在解析开始前注册监听器，解析完成后移除； 大模型回调可能来自任意线程（包括 parallelStream 的 ForkJoinPool
 * 线程），因此用静态注册表而不是 ThreadLocal。
 * </p>
 */
@Slf4j
public class LlmStreamEventPublisher {

    private static final Map<Long, List<Listener>> LISTENERS = new ConcurrentHashMap<>();

    /** 大模型流式标准事件的订阅者（SSE 通道实现） */
    public interface Listener {
        default void onThinkingStart() {}

        default void onThinkingDelta(String content) {}

        default void onThinkingEnd() {}

        default void onMessageStart() {}

        default void onMessageDelta(String content) {}

        default void onMessageEnd() {}

        default void onError(String code, String message) {}
    }

    private LlmStreamEventPublisher() {}

    /** 注册 queryId 的事件监听器 */
    public static void addListener(Long queryId, Listener listener) {
        if (queryId == null || listener == null) {
            return;
        }
        LISTENERS.computeIfAbsent(queryId, k -> new CopyOnWriteArrayList<>()).add(listener);
    }

    /** 解析结束时移除该 queryId 的全部监听器 */
    public static void removeListeners(Long queryId) {
        if (queryId != null) {
            LISTENERS.remove(queryId);
        }
    }

    public static void fireThinkingStart(Long queryId) {
        dispatch(queryId, l -> l.onThinkingStart());
    }

    public static void fireThinkingDelta(Long queryId, String content) {
        dispatch(queryId, l -> l.onThinkingDelta(content));
    }

    public static void fireThinkingEnd(Long queryId) {
        dispatch(queryId, l -> l.onThinkingEnd());
    }

    public static void fireMessageStart(Long queryId) {
        dispatch(queryId, l -> l.onMessageStart());
    }

    public static void fireMessageDelta(Long queryId, String content) {
        dispatch(queryId, l -> l.onMessageDelta(content));
    }

    public static void fireMessageEnd(Long queryId) {
        dispatch(queryId, l -> l.onMessageEnd());
    }

    public static void fireError(Long queryId, String code, String message) {
        dispatch(queryId, l -> l.onError(code, message));
    }

    private static void dispatch(Long queryId, java.util.function.Consumer<Listener> action) {
        if (queryId == null) {
            return;
        }
        List<Listener> listeners = LISTENERS.get(queryId);
        if (listeners == null) {
            return;
        }
        for (Listener listener : listeners) {
            try {
                action.accept(listener);
            } catch (Exception e) {
                // 单个监听器失败不影响其它监听器与大模型调用本身
                log.warn("llm stream event dispatch failed, queryId:{}", queryId, e);
            }
        }
    }

    /** 简单工具：非空内容才转发，避免空 delta 洗版 */
    static boolean hasText(String s) {
        return StringUtils.isNotEmpty(s);
    }
}
