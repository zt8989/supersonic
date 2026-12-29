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

    /**
     * editedStatement 服务端长度上限（字符，item 58）：会话树 payload 列本身无硬限（MySQL json / H2 text /
     * PG jsonb），但用户可控文本落库必须有服务端上限——超长 payload 一旦写库失败会被 onRunStart catch
     * 静默吞掉，correct_sql ui-action 节点丢失（恰是 item 55 要治的症状）。取值依据：按最坏情况估算，
     * 8000 字符 ≈ 48KB（UTF-8 3 字节/汉字，JSON 控制符转义最多 6 倍），仍在 MySQL TEXT 64KB 列宽内；
     * 16K 字符最坏可达 96KB 会超列宽，故取 8K。
     */
    public static final int MAX_EDITED_STATEMENT_LENGTH = 8000;

    /**
     * 截断标记凭据（唯一标识服务端截断产物）：供 truncated 标注复用。 注意不能作为「跳过处理」的短路条件——用户原文若恰好含此标记且超限，
     * 仍必须重截断以维持硬上限（幂等由「产物恒 ≤ 上限」结构性保证，见 limitEditedStatement）。
     */
    public static final String TRUNCATION_MARKER_TAG = "[server-truncated]";

    /** 截断标记模板：%d=原始长度 / 服务端上限；长度随位数微变，必须先格式化再预留预算 */
    private static final String TRUNCATION_MARKER_TEMPLATE =
            "\n/* [server-truncated] 原始长度 %d 字符，超过服务端上限 %d，已截断；仅影响会话树记录展示，不影响执行 */";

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

    /**
     * item 58：editedStatement 超限截断（上限 MAX_EDITED_STATEMENT_LENGTH，review MEDIUM-1 口径）。 契约：
     * <ul>
     * <li>硬上限：marker 预算算进上限内（cut = 上限 - marker 长度），输出恒 ≤ 上限；</li>
     * <li>幂等：产物（含已截断文本）恒 ≤ 上限，再次应用走首分支原样返回，不二次追加/不改写 marker；</li>
     * <li>原始长度准确：marker 记录本次截断前真值（run() 先截、recorder 后进时长度不变，真值保留）；</li>
     * <li>未超限原样返回（同引用），null 安全；cut 落在代理对中间时回退 1 字符不拆散增补字符。</li>
     * </ul>
     */
    public static String limitEditedStatement(String statement) {
        if (statement == null || statement.length() <= MAX_EDITED_STATEMENT_LENGTH) {
            return statement;
        }
        // marker 长度随原始长度位数微变：先格式化取真值，再从上限里预留预算，保证输出恒 ≤ 上限
        String marker = String.format(TRUNCATION_MARKER_TEMPLATE, statement.length(),
                MAX_EDITED_STATEMENT_LENGTH);
        int cut = MAX_EDITED_STATEMENT_LENGTH - marker.length();
        // 避免拆散代理对（emoji 等增补字符），宁可少 1 字符
        if (Character.isHighSurrogate(statement.charAt(cut - 1))) {
            cut--;
        }
        return statement.substring(0, cut) + marker;
    }

    /** 判定文本是否为（或含）服务端截断产物：truncated 标注凭据（review MEDIUM-1，替代长度变化判定） */
    public static boolean isTruncatedEditedStatement(String statement) {
        return statement != null && statement.contains(TRUNCATION_MARKER_TAG);
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
