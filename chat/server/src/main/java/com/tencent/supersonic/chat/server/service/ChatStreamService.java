package com.tencent.supersonic.chat.server.service;

import com.tencent.supersonic.chat.server.stream.ChatStreamReq;
import com.tencent.supersonic.common.pojo.User;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Chat 全链路流式编排（AG-UI 事件协议，SSE）。
 *
 * <p>
 * 单一编排流接口：前端只发问句与上下文，服务端驱动解析 → 服务端自动执行 top-1 候选 →
 * 执行结果转 A2UI 渲染消息，全程 SQL 不经过前端。事件协议见 README
 * 「AG-UI 事件协议与 A2UI 组件目录」章节。
 * </p>
 */
public interface ChatStreamService {

    /**
     * 建立 AG-UI SSE 流：带 runId 幂等（重复 runId 直接回 RUN_ERROR，不开新 run），
     * 异步执行编排并推送事件，异常落 RUN_ERROR（真实原因），正常结束落 RUN_FINISHED。
     */
    SseEmitter stream(ChatStreamReq req, User user);
}
