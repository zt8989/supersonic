package com.tencent.supersonic.chat.server.service;

import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 解析链路 SSE 流式通道（issue #69）：以标准事件把大模型流式阶段转发给前端， 并在解析结束时回传解析结果。事件标准见 README「大模型流式事件标准」：
 * thinking_start / thinking_delta / thinking_end / message_start / message_delta / message_end /
 * error / parse_result。
 */
public interface ChatParseStreamService {

    /**
     * 建立解析 SSE 流：预先创建 questionId 并注册流式事件监听，异步执行解析， 解析结束后发 parse_result（或 LLM 调用失败时发 error）并结束流。
     */
    SseEmitter streamParse(ChatParseReq chatParseReq);
}
