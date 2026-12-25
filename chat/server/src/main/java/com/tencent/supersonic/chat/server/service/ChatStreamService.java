package com.tencent.supersonic.chat.server.service;

import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.stream.ChatStreamReq;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

/**
 * Chat 全链路流式编排（AG-UI 事件协议，SSE）。
 *
 * <p>
 * 单一编排流接口：前端只发问句与上下文，服务端驱动解析 → 服务端自动执行 top-1 候选 → 执行结果转 A2UI 渲染消息，全程 SQL 不经过前端。事件协议见 README 「AG-UI
 * 事件协议与 A2UI 组件目录」章节。
 * </p>
 */
public interface ChatStreamService {

    /**
     * 建立 AG-UI SSE 流：带 runId 幂等（重复 runId 直接回 RUN_ERROR，不开新 run）， 异步执行编排并推送事件，异常落
     * RUN_ERROR（真实原因），正常结束落 RUN_FINISHED。
     */
    SseEmitter stream(ChatStreamReq req, User user);

    /**
     * 历史问答卡片重建：由已持久化的 QueryResult + 候选解析，确定性重建与直播 run 完全一致的 A2UI v1.0 消息序列（同样的 surfaceId/组件
     * id/dataModel），供历史接口 返回、前端还原 A2UI surface。无渲染内容的记录返回空列表。
     */
    List<Map<String, Object>> rebuildA2uiMessages(QueryResult queryResult,
            List<SemanticParseInfo> candidates);
}
