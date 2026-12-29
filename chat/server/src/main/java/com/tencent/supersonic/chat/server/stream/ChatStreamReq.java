package com.tencent.supersonic.chat.server.stream;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilters;
import lombok.Builder;
import lombok.Data;

/**
 * POST /api/chat/query/stream 入参：前端只发问句与上下文，SQL 永远不经过前端。
 *
 * <p>
 * queryText 非空走完整 run（解析 → 服务端自动执行 top-1 候选）；queryId + parseId 非空且 queryText 为空走「切换候选」run（只带
 * parseId，服务端取回已落库的解析再执行）。
 * </p>
 */
@Data
@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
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

    /**
     * 修正 S2SQL 重执行（correct_sql）标记：仅用于会话树 ui-action 落库（item 55）， 服务端永不执行该文本（永远执行已落库解析，无任意 SQL 执行入口）
     */
    private String editedStatement;

    /** 跳过大模型解析（规则路径，供 e2e/回退场景） */
    private boolean disableLLM = false;

    /** 重新查询 run：覆盖解析的日期范围（聊天 UI 只走流式后的同步重查入口） */
    private com.tencent.supersonic.common.pojo.DateConf dateInfo;

    /** 重新查询 run：覆盖解析的维度筛选 */
    private java.util.Set<com.tencent.supersonic.headless.api.pojo.request.QueryFilter> dimensionFilters;

    /** AG-UI RunAgentInput.forwardedProps：官方 SDK 客户端把应用参数放在这里 */
    private java.util.Map<String, Object> forwardedProps;

    /**
     * 官方 @ag-ui/client 发送的是 AG-UI RunAgentInput 信封，应用参数在 forwardedProps； 直接 HTTP
     * 调用（e2e/脚本）仍可传顶层字段。此方法把 forwardedProps 展平到顶层字段。
     */
    @SuppressWarnings("unchecked")
    public void applyForwardedProps() {
        if (forwardedProps == null || forwardedProps.isEmpty()) {
            return;
        }
        ObjectMapper mapper = new ObjectMapper();
        if (queryText == null) {
            queryText = str(forwardedProps.get("queryText"));
        }
        if (chatId == null && forwardedProps.get("chatId") != null) {
            chatId = mapper.convertValue(forwardedProps.get("chatId"), Integer.class);
        }
        if (agentId == null && forwardedProps.get("agentId") != null) {
            agentId = mapper.convertValue(forwardedProps.get("agentId"), Integer.class);
        }
        if (dataSetId == null && forwardedProps.get("dataSetId") != null) {
            dataSetId = mapper.convertValue(forwardedProps.get("dataSetId"), Long.class);
        }
        if (queryFilters == null && forwardedProps.get("queryFilters") != null) {
            queryFilters =
                    mapper.convertValue(forwardedProps.get("queryFilters"), QueryFilters.class);
        }
        if (queryId == null && forwardedProps.get("queryId") != null) {
            queryId = mapper.convertValue(forwardedProps.get("queryId"), Long.class);
        }
        if (parseId == null && forwardedProps.get("parseId") != null) {
            parseId = mapper.convertValue(forwardedProps.get("parseId"), Integer.class);
        }
        if (editedStatement == null && forwardedProps.get("editedStatement") != null) {
            editedStatement = str(forwardedProps.get("editedStatement"));
        }
        if (dateInfo == null && forwardedProps.get("dateInfo") != null) {
            dateInfo = mapper.convertValue(forwardedProps.get("dateInfo"),
                    com.tencent.supersonic.common.pojo.DateConf.class);
        }
        if (dimensionFilters == null && forwardedProps.get("dimensionFilters") != null) {
            dimensionFilters = mapper.convertValue(forwardedProps.get("dimensionFilters"),
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.Set<com.tencent.supersonic.headless.api.pojo.request.QueryFilter>>() {});
        }
        // 注意：editedStatement 仅用于会话树 correct_sql ui-action 记录（item 55），不进入任何
        // 执行链路；服务端永远执行已落库解析，不存在任意 SQL 执行入口（对齐上游）
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
