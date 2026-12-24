package com.tencent.supersonic.chat.server.stream;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AG-UI 事件信封：所有事件统一携带 type、runId、timestamp、schemaVersion，
 * 阶段相关字段放在各自的具名字段，剩余载荷放 {@link #data}。
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AgUiEvent {

    private String type;
    private String runId;
    private Long timestamp;
    private String schemaVersion;

    /** RUN_STARTED：threadId（= chatId） */
    private Long threadId;

    /** TOOL_CALL_* / TOOL_CALL_RESULT：工具调用标识 */
    private String toolCallId;
    /** TOOL_CALL_*：阶段名 */
    private String toolCallName;
    /** TOOL_CALL_ARGS：阶段增量（完整 args 的 JSON 文本） */
    private String delta;
    /** TOOL_CALL_ARGS：阶段元数据 */
    private Map<String, Object> metadata;

    /** STATE_SNAPSHOT：全量状态 */
    private Map<String, Object> snapshot;
    /** STATE_DELTA：JSON Patch 操作数组 */
    private java.util.List<Map<String, Object>> deltaOps;

    /** TOOL_CALL_RESULT：结果内容（queryId、行数、列结构） */
    private Map<String, Object> content;

    /** CUSTOM：事件名（固定 "a2ui"） */
    private String name;
    /** CUSTOM：A2UI 消息 */
    private Map<String, Object> value;

    /** RUN_ERROR：错误码与真实原因 */
    private String code;
    private String message;

    public static AgUiEvent of(AgUiEventType eventType, String runId) {
        AgUiEvent event = new AgUiEvent();
        event.setType(eventType.name());
        event.setRunId(runId);
        event.setTimestamp(System.currentTimeMillis());
        event.setSchemaVersion(AgUiEventType.SCHEMA_VERSION);
        return event;
    }

    /** 便捷构造：带额外载荷的 CUSTOM a2ui 事件 */
    public static AgUiEvent a2ui(String runId, Map<String, Object> message) {
        AgUiEvent event = of(AgUiEventType.CUSTOM, runId);
        event.setName(AgUiEventType.A2UI_CUSTOM_NAME);
        event.setValue(message);
        return event;
    }

    public static Map<String, Object> patch(String op, String path, Object value) {
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("op", op);
        patch.put("path", path);
        patch.put("value", value);
        return patch;
    }
}
