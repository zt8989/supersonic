package com.tencent.supersonic.chat.server.pojo.session;

import com.tencent.supersonic.chat.server.stream.ChatStreamReq;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话树节点 payload 工厂（issue #75）。统一 LinkedHashMap 保持键序，Jackson 序列化后落 s2_chat_node.payload（PG jsonb /
 * H2 TEXT / MySQL JSON）。键名与设计文档「节点 payload（对齐 pi 会话系统）」一致。
 */
public final class SessionNodePayloads {

    private SessionNodePayloads() {}

    // ---------- session（根，每会话一条） ----------
    public static Map<String, Object> session(Long chatId, Long agentId, String title,
            String createdBy) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("version", 1);
        payload.put("chatId", chatId);
        payload.put("agentId", agentId);
        payload.put("title", title);
        payload.put("createdBy", createdBy);
        return payload;
    }

    // ---------- message: system ----------
    /**
     * role=system：完整系统提示词全文 + 分区。会话首 run 必落；之后 hash 相同不落（run 条目带 promptRef 指向活跃链最新 system 节点，决策 6）。
     */
    public static Map<String, Object> systemMessage(String promptId, String hash, String fullText,
            Map<String, Object> sections) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("role", ChatNodeTypes.ROLE_SYSTEM);
        payload.put("promptId", promptId);
        payload.put("hash", hash);
        List<Map<String, Object>> blocks = new ArrayList<>();
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", ChatNodeTypes.BLOCK_TEXT);
        block.put("text", fullText);
        blocks.add(block);
        payload.put("blocks", blocks);
        payload.put("sections", sections == null ? new LinkedHashMap<>() : sections);
        return payload;
    }

    // ---------- message: user（两个 text 块：问题 + system-reminder；前端只渲染问题块） ----------
    public static Map<String, Object> userMessage(String question, String systemReminder) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("role", ChatNodeTypes.ROLE_USER);
        List<Map<String, Object>> blocks = new ArrayList<>();
        Map<String, Object> questionBlock = new LinkedHashMap<>();
        questionBlock.put("type", ChatNodeTypes.BLOCK_TEXT);
        questionBlock.put("text", question == null ? "" : question);
        blocks.add(questionBlock);
        if (systemReminder != null && !systemReminder.isEmpty()) {
            Map<String, Object> reminderBlock = new LinkedHashMap<>();
            reminderBlock.put("type", ChatNodeTypes.BLOCK_TEXT);
            reminderBlock.put("text", systemReminder);
            blocks.add(reminderBlock);
        }
        payload.put("blocks", blocks);
        return payload;
    }

    // ---------- message: assistant（一次 LLM 调用） ----------
    public static Map<String, Object> assistantMessage(String callId, String stage,
            String thinkingText, String toolCallId, String toolName, Map<String, Object> toolArgs,
            Map<String, Object> meta) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("role", ChatNodeTypes.ROLE_ASSISTANT);
        payload.put("callId", callId);
        payload.put("stage", stage);
        List<Map<String, Object>> blocks = new ArrayList<>();
        if (thinkingText != null && !thinkingText.isEmpty()) {
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("type", ChatNodeTypes.BLOCK_THINKING);
            block.put("text", thinkingText);
            blocks.add(block);
        }
        if (toolCallId != null) {
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("type", ChatNodeTypes.BLOCK_TOOL_CALL);
            block.put("toolCallId", toolCallId);
            block.put("name", toolName);
            block.put("args", toolArgs == null ? new LinkedHashMap<>() : toolArgs);
            blocks.add(block);
        }
        payload.put("blocks", blocks);
        if (meta != null && !meta.isEmpty()) {
            payload.put("meta", meta);
        }
        return payload;
    }

    /**
     * assistant.meta：来源 langchain4j ChatResponse.tokenUsage()。拿不到的字段省略，不造数。
     */
    public static Map<String, Object> assistantMeta(String provider, String model,
            String thinkingLevel, Double temperature, Integer inputTokens, Integer outputTokens,
            Integer totalTokens, Long costMs) {
        Map<String, Object> meta = new LinkedHashMap<>();
        putIfNotNull(meta, "provider", provider);
        putIfNotNull(meta, "model", model);
        putIfNotNull(meta, "thinkingLevel", thinkingLevel);
        putIfNotNull(meta, "temperature", temperature);
        putIfNotNull(meta, "inputTokens", inputTokens);
        putIfNotNull(meta, "outputTokens", outputTokens);
        putIfNotNull(meta, "totalTokens", totalTokens);
        putIfNotNull(meta, "costMs", costMs);
        return meta;
    }

    // ---------- message: toolResult ----------
    public static Map<String, Object> toolResult(String toolCallId, String name, String status,
            Object output, Long costMs) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("role", ChatNodeTypes.ROLE_TOOL_RESULT);
        payload.put("toolCallId", toolCallId);
        payload.put("name", name);
        payload.put("status", status);
        payload.put("output", output);
        putIfNotNull(payload, ChatNodeTypes.KEY_COST_MS, costMs);
        return payload;
    }

    // ---------- custom: run ----------
    public static Map<String, Object> runStarted(String runId, boolean fromLeaf, String model,
            String thinkingLevel, String promptRef, String promptHash, Long queryId) {
        Map<String, Object> payload = run(ChatNodeTypes.RUN_STARTED, runId);
        payload.put(ChatNodeTypes.KEY_PARENT_LEAF, fromLeaf);
        putIfNotNull(payload, ChatNodeTypes.KEY_MODEL, model);
        putIfNotNull(payload, ChatNodeTypes.KEY_THINKING_LEVEL, thinkingLevel);
        putIfNotNull(payload, ChatNodeTypes.KEY_PROMPT_REF, promptRef);
        putIfNotNull(payload, ChatNodeTypes.KEY_PROMPT_HASH, promptHash);
        putIfNotNull(payload, ChatNodeTypes.KEY_QUERY_ID, queryId);
        return payload;
    }

    public static Map<String, Object> runFinished(String runId, Long costMs, Long queryId) {
        Map<String, Object> payload = run(ChatNodeTypes.RUN_FINISHED, runId);
        putIfNotNull(payload, ChatNodeTypes.KEY_COST_MS, costMs);
        putIfNotNull(payload, ChatNodeTypes.KEY_QUERY_ID, queryId);
        return payload;
    }

    public static Map<String, Object> runError(String runId, String code, String message,
            String stage, Long queryId) {
        Map<String, Object> payload = run(ChatNodeTypes.RUN_ERROR, runId);
        Map<String, Object> error = new LinkedHashMap<>();
        error.put(ChatNodeTypes.KEY_ERROR_CODE, code);
        error.put(ChatNodeTypes.KEY_ERROR_MESSAGE, message);
        putIfNotNull(error, ChatNodeTypes.KEY_ERROR_STAGE, stage);
        payload.put(ChatNodeTypes.KEY_ERROR, error);
        putIfNotNull(payload, ChatNodeTypes.KEY_QUERY_ID, queryId);
        return payload;
    }

    private static Map<String, Object> run(String phase, String runId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(ChatNodeTypes.KEY_CUSTOM_TYPE, ChatNodeTypes.CUSTOM_RUN);
        payload.put("phase", phase);
        payload.put(ChatNodeTypes.KEY_RUN_ID, runId);
        return payload;
    }

    // ---------- custom: state ----------
    public static Map<String, Object> state(Map<String, Object> snapshot) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(ChatNodeTypes.KEY_CUSTOM_TYPE, ChatNodeTypes.CUSTOM_STATE);
        payload.put("snapshot", snapshot == null ? new LinkedHashMap<>() : snapshot);
        return payload;
    }

    // ---------- custom: candidate（渲染子集 + parseId 引旧表兜底，决策 2） ----------
    public static Map<String, Object> candidate(Long candidateId, Double score, String queryMode,
            Long dataSetId, String dataSetName, String parsedS2SQL, String correctedS2SQL,
            String querySQL, List<String> metrics, List<String> dimensions, Object dateInfo,
            String thought, Long parseId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(ChatNodeTypes.KEY_CUSTOM_TYPE, ChatNodeTypes.CUSTOM_CANDIDATE);
        putIfNotNull(payload, "candidateId", candidateId);
        putIfNotNull(payload, "score", score);
        putIfNotNull(payload, "queryMode", queryMode);
        putIfNotNull(payload, "dataSetId", dataSetId);
        putIfNotNull(payload, "dataSetName", dataSetName);
        Map<String, Object> sqlInfo = new LinkedHashMap<>();
        putIfNotNull(sqlInfo, "parsedS2SQL", parsedS2SQL);
        putIfNotNull(sqlInfo, "correctedS2SQL", correctedS2SQL);
        putIfNotNull(sqlInfo, "querySQL", querySQL);
        payload.put("sqlInfo", sqlInfo);
        putIfNotNull(payload, "metrics", metrics);
        putIfNotNull(payload, "dimensions", dimensions);
        putIfNotNull(payload, "dateInfo", dateInfo);
        putIfNotNull(payload, "thought", thought);
        putIfNotNull(payload, "parseId", parseId);
        return payload;
    }

    // ---------- custom: a2ui（重建重放用） ----------
    public static Map<String, Object> a2ui(String op, String surfaceId, Map<String, Object> body) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(ChatNodeTypes.KEY_CUSTOM_TYPE, ChatNodeTypes.CUSTOM_A2UI);
        payload.put("op", op);
        payload.put("surfaceId", surfaceId);
        payload.put("body", body == null ? new LinkedHashMap<>() : body);
        return payload;
    }

    // ---------- custom: ui-action（fork 触发器） ----------
    public static Map<String, Object> uiAction(String action, Long candidateId, String sql,
            Double score) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(ChatNodeTypes.KEY_CUSTOM_TYPE, ChatNodeTypes.CUSTOM_UI_ACTION);
        payload.put("action", action);
        putIfNotNull(payload, "candidateId", candidateId);
        if (sql != null) {
            // item 58：sql（含 editedStatement 与 forwardedProps.uiAction.sql 两个入口）统一过
            // 服务端长度上限（硬上限 ≤ MAX，幂等），超限截断并带 truncated 标记，ui-action 节点
            // 不因超长 payload 写库失败被 onRunStart 静默吞掉
            String limitedSql = ChatStreamReq.limitEditedStatement(sql);
            putIfNotNull(payload, "sql", limitedSql);
            // truncated 判定按截断标记凭据而非本次长度变化（review MEDIUM-1）：run() 已截断的
            // 文本二次进入时幂等返回、长度不变，长度判定会漏标
            if (ChatStreamReq.isTruncatedEditedStatement(limitedSql)) {
                payload.put("truncated", true);
            }
        }
        putIfNotNull(payload, "score", score);
        return payload;
    }

    // ---------- custom: summary / context_edit（只定义类型，不实现，决策 3） ----------
    public static Map<String, Object> summaryPlaceholder() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(ChatNodeTypes.KEY_CUSTOM_TYPE, ChatNodeTypes.CUSTOM_SUMMARY);
        return payload;
    }

    public static Map<String, Object> contextEditPlaceholder() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(ChatNodeTypes.KEY_CUSTOM_TYPE, ChatNodeTypes.CUSTOM_CONTEXT_EDIT);
        return payload;
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }
}
