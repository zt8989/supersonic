package com.tencent.supersonic.chat.server.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.chat.server.service.ChatParseStreamService;
import com.tencent.supersonic.chat.server.service.ChatQueryService;
import com.tencent.supersonic.common.pojo.ResultData;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.chat.parser.llm.LlmStreamEventPublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 解析链路 SSE 流式通道实现（issue #69）。
 *
 * <p>
 * 事件标准与前端 chat-sdk 共用同一份定义（README「大模型流式事件标准」）。规则要点： 任何事件到达都算「有活动」，前端按空闲超时判定断流；LLM 调用失败（含流式空闲超时）发
 * error 事件并带真实原因，其余解析结果发 parse_result（ResultData 包装，与 REST /parse 响应同构）。 同步回退（如 Dify 无流式）期间没有 LLM
 * 事件，靠周期性 SSE 注释行（: keep-alive）保活， 前端对「任意字节」重置空闲计时，因此不误判超时。
 * </p>
 */
@Service("ChatParseStreamService")
@Slf4j
public class ChatParseStreamServiceImpl implements ChatParseStreamService {

    /** keep-alive 注释行间隔（秒）：必须小于空闲超时（默认 30s），保证前端空闲计时被持续重置 */
    private static final long KEEP_ALIVE_INTERVAL_SECONDS = 15;

    private static final ExecutorService PARSE_EXECUTOR = Executors.newFixedThreadPool(16, r -> {
        Thread thread = new Thread(r, "chat-parse-stream");
        thread.setDaemon(true);
        return thread;
    });

    private static final ScheduledExecutorService KEEP_ALIVE_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "chat-parse-stream-keepalive");
                thread.setDaemon(true);
                return thread;
            });

    @Autowired
    private ChatQueryService chatQueryService;

    @Autowired
    private ChatManageService chatManageService;

    @Autowired
    private ObjectMapper objectMapper;

    @Override
    public SseEmitter streamParse(ChatParseReq chatParseReq) {
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean closed = new AtomicBoolean(false);

        Long queryId = chatParseReq.getQueryId();
        if (queryId == null) {
            // 预先创建 questionId：流式事件监听按 questionId 关联（ChatQueryServiceImpl.parse
            // 看到 queryId 非空就不再重复创建）
            queryId = chatManageService.createChatQuery(chatParseReq);
            chatParseReq.setQueryId(queryId);
        }
        Long finalQueryId = queryId;

        // 1.注册大模型流式事件监听 → SSE 标准事件转发
        LlmStreamEventPublisher.addListener(finalQueryId, new LlmStreamEventPublisher.Listener() {
            @Override
            public void onThinkingStart() {
                sendNamedEvent(emitter, closed, "thinking_start", tsPayload());
            }

            @Override
            public void onThinkingDelta(String content) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("content", content);
                sendNamedEvent(emitter, closed, "thinking_delta", payload);
            }

            @Override
            public void onThinkingEnd() {
                sendNamedEvent(emitter, closed, "thinking_end", tsPayload());
            }

            @Override
            public void onMessageStart() {
                sendNamedEvent(emitter, closed, "message_start", tsPayload());
            }

            @Override
            public void onMessageDelta(String content) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("content", content);
                sendNamedEvent(emitter, closed, "message_delta", payload);
            }

            @Override
            public void onMessageEnd() {
                Map<String, Object> payload = tsPayload();
                payload.put("finishReason", "stop");
                sendNamedEvent(emitter, closed, "message_end", payload);
            }

            @Override
            public void onError(String code, String message) {
                sendNamedEvent(emitter, closed, "error", errorPayload(code, message));
            }
        });

        // 2.keep-alive：同步回退（无 LLM 事件）期间防止前端空闲超时误判
        ScheduledFuture<?> keepAlive = KEEP_ALIVE_SCHEDULER.scheduleAtFixedRate(() -> {
            try {
                if (!closed.get()) {
                    synchronized (emitter) {
                        emitter.send(SseEmitter.event().comment("keep-alive"));
                    }
                }
            } catch (Exception e) {
                closed.set(true);
            }
        }, KEEP_ALIVE_INTERVAL_SECONDS, KEEP_ALIVE_INTERVAL_SECONDS, TimeUnit.SECONDS);

        Runnable cleanup = () -> {
            closed.set(true);
            keepAlive.cancel(false);
            LlmStreamEventPublisher.removeListeners(finalQueryId);
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(t -> cleanup.run());

        // 3.异步执行解析，结束时回传解析结果或 error
        PARSE_EXECUTOR.submit(() -> {
            try {
                ChatParseResp resp = chatQueryService.parse(chatParseReq);
                if (resp.getState() == ParseResp.ParseState.FAILED
                        && resp.getErrorType() == ParseResp.ErrorType.LLM_CALL_FAILED) {
                    // 大模型调用失败（含流式空闲超时）：按标准发 error 并带真实原因，之后不再有事件
                    sendNamedEvent(emitter, closed, "error",
                            errorPayload("llm_call_failed", resp.getErrorMsg()));
                } else {
                    sendNamedEvent(emitter, closed, "parse_result", ResultData.success(resp),
                            MediaType.APPLICATION_JSON);
                }
            } catch (Exception e) {
                log.error("chat parse stream failed, queryId:{}", finalQueryId, e);
                sendNamedEvent(emitter, closed, "error",
                        errorPayload("parse_failed", String.valueOf(e.getMessage())));
            } finally {
                try {
                    emitter.complete();
                } catch (Exception ignore) {
                    // 客户端已断开等情况
                }
            }
        });
        return emitter;
    }

    private Map<String, Object> tsPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ts", System.currentTimeMillis());
        return payload;
    }

    private Map<String, Object> errorPayload(String code, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", code);
        payload.put("message", message);
        return payload;
    }

    /** 发送具名 SSE 事件；流已关闭（前端断开/超时）时静默丢弃 */
    private synchronized void sendNamedEvent(SseEmitter emitter, AtomicBoolean closed,
            String eventName, Object data) {
        sendNamedEvent(emitter, closed, eventName, data, null);
    }

    private void sendNamedEvent(SseEmitter emitter, AtomicBoolean closed, String eventName,
            Object data, MediaType mediaType) {
        if (closed.get()) {
            return;
        }
        try {
            synchronized (emitter) {
                if (mediaType != null) {
                    emitter.send(SseEmitter.event().name(eventName).data(toJson(data), mediaType));
                } else {
                    emitter.send(SseEmitter.event().name(eventName).data(toJson(data)));
                }
            }
        } catch (Exception e) {
            // 客户端断开后 send 抛异常：标记关闭，后续事件全部丢弃
            closed.set(true);
        }
    }

    private String toJson(Object data) {
        try {
            return objectMapper.writeValueAsString(data);
        } catch (Exception e) {
            return "{}";
        }
    }
}
