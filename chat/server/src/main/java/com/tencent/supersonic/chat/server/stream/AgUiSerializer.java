package com.tencent.supersonic.chat.server.stream;

import com.agui.community.core.event.Event;
import com.agui.community.core.event.EventType;
import com.agui.community.core.serialization.SerializationException;
import com.agui.community.core.serialization.Serializer;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AG-UI 官方社区 Java SDK（com.agui.community:java-core）的 Serializer 接口的 Jackson 实现。
 *
 * <p>
 * 序列化目标与官方 TS 侧 @ag-ui/encoder 输出对齐：事件 record 的 JSON 含 {@code type}（EventType 枚举名）与各具名字段，忽略
 * rawEvent() 与 null 字段； 反序列化支持 RunAgentInput 等 record。
 * </p>
 */
public class AgUiSerializer implements Serializer {

    /** CUSTOM 事件名：A2UI 渲染消息固定用 "a2ui" */
    public static final String A2UI_CUSTOM_NAME = "a2ui";

    private static final ObjectMapper MAPPER =
            new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL)
                    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    static {
        MAPPER.addMixIn(Event.class, EventMixIn.class);
    }

    /** rawEvent() 是 SDK 事件的回执字段（透传原始载荷），不参与线格式 */
    abstract static class EventMixIn {
        @JsonIgnore
        public abstract Object rawEvent();
    }

    /** 官方 java-client 反序列化 Event 接口时按线格式 type 字段分发到的具体事件 record */
    private static final Map<String, Class<? extends Event>> EVENT_CLASSES = buildEventClasses();

    private static Map<String, Class<? extends Event>> buildEventClasses() {
        Map<String, Class<? extends Event>> classes = new LinkedHashMap<>();
        classes.put(EventType.RUN_STARTED.name(),
                com.agui.community.core.event.RunStartedEvent.class);
        classes.put(EventType.RUN_FINISHED.name(),
                com.agui.community.core.event.RunFinishedEvent.class);
        classes.put(EventType.RUN_ERROR.name(), com.agui.community.core.event.RunErrorEvent.class);
        classes.put(EventType.STEP_STARTED.name(),
                com.agui.community.core.event.StepStartedEvent.class);
        classes.put(EventType.STEP_FINISHED.name(),
                com.agui.community.core.event.StepFinishedEvent.class);
        classes.put(EventType.TEXT_MESSAGE_START.name(),
                com.agui.community.core.event.TextMessageStartEvent.class);
        classes.put(EventType.TEXT_MESSAGE_CONTENT.name(),
                com.agui.community.core.event.TextMessageContentEvent.class);
        classes.put(EventType.TEXT_MESSAGE_END.name(),
                com.agui.community.core.event.TextMessageEndEvent.class);
        classes.put(EventType.TEXT_MESSAGE_CHUNK.name(),
                com.agui.community.core.event.TextMessageChunkEvent.class);
        classes.put(EventType.TOOL_CALL_START.name(),
                com.agui.community.core.event.ToolCallStartEvent.class);
        classes.put(EventType.TOOL_CALL_ARGS.name(),
                com.agui.community.core.event.ToolCallArgsEvent.class);
        classes.put(EventType.TOOL_CALL_END.name(),
                com.agui.community.core.event.ToolCallEndEvent.class);
        classes.put(EventType.TOOL_CALL_CHUNK.name(),
                com.agui.community.core.event.ToolCallChunkEvent.class);
        classes.put(EventType.TOOL_CALL_RESULT.name(),
                com.agui.community.core.event.ToolCallResultEvent.class);
        classes.put(EventType.STATE_SNAPSHOT.name(),
                com.agui.community.core.event.StateSnapshotEvent.class);
        classes.put(EventType.STATE_DELTA.name(),
                com.agui.community.core.event.StateDeltaEvent.class);
        classes.put(EventType.MESSAGES_SNAPSHOT.name(),
                com.agui.community.core.event.MessagesSnapshotEvent.class);
        classes.put(EventType.RAW.name(), com.agui.community.core.event.RawEvent.class);
        classes.put(EventType.CUSTOM.name(), com.agui.community.core.event.CustomEvent.class);
        return classes;
    }

    public static final AgUiSerializer INSTANCE = new AgUiSerializer();

    @Override
    public String serialize(Object value) {
        try {
            JsonNode node = MAPPER.valueToTree(value);
            // SDK 事件 record 的 type() 是派生属性而非 record component，Jackson 不会输出；
            // 线格式要求首字段 type（与 @ag-ui/encoder 输出对齐）
            if (value instanceof Event event && node instanceof ObjectNode obj) {
                ObjectNode withType = MAPPER.createObjectNode();
                withType.put("type", event.type().name());
                withType.setAll(obj);
                node = withType;
            }
            return MAPPER.writeValueAsString(node);
        } catch (Exception e) {
            throw new SerializationException("serialize failed: " + e.getMessage(), e);
        }
    }

    @Override
    public <T> T deserialize(String json, Class<T> type) {
        try {
            // 官方 java-client HttpAgent 反序列化 SSE 事件时目标是 Event 接口（抽象类型），
            // 按 type 字段分发到具体 record
            if (type == Event.class) {
                JsonNode node = MAPPER.readTree(json);
                Class<? extends Event> impl =
                        EVENT_CLASSES.getOrDefault(node.path("type").asText(), null);
                if (impl != null) {
                    return type.cast(MAPPER.treeToValue(node, impl));
                }
            }
            return MAPPER.readValue(json, type);
        } catch (Exception e) {
            throw new SerializationException("deserialize failed: " + e.getMessage(), e);
        }
    }

    @Override
    public <T> java.util.List<T> deserializeList(String json, Class<T> type) {
        try {
            return MAPPER.readValue(json,
                    MAPPER.getTypeFactory().constructCollectionType(java.util.List.class, type));
        } catch (Exception e) {
            throw new SerializationException("deserializeList failed: " + e.getMessage(), e);
        }
    }
}
