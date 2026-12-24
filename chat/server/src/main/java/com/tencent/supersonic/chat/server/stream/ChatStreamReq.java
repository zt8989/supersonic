package com.tencent.supersonic.chat.server.stream;

import com.tencent.supersonic.headless.api.pojo.request.QueryFilters;
import lombok.Builder;
import lombok.Data;

/**
 * POST /api/chat/query/stream 入参：前端只发问句与上下文，SQL 永远不经过前端。
 *
 * <p>
 * queryText 非空走完整 run（解析 → 服务端自动执行 top-1 候选）；queryId + parseId 非空且
 * queryText 为空走「切换候选」run（只带 parseId，服务端取回已落库的解析再执行）。
 * </p>
 */
@Data
@Builder
public class ChatStreamReq {

    /** 幂等键：同一 runId 的重复请求不会开新 run */
    private String runId;

    private String queryText;

    private Integer chatId;

    private Integer agentId;

    /** 数据集（兼容旧 modelId 概念） */
    private Long dataSetId;

    private QueryFilters queryFilters;

    /** 切换候选 run：目标 questionId */
    private Long queryId;

    /** 切换候选 run：目标 parseId */
    private Integer parseId;

    /** 跳过大模型解析（规则路径，供 e2e/回退场景） */
    private boolean disableLLM = false;
}
