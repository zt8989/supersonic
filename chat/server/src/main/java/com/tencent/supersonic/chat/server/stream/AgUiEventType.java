package com.tencent.supersonic.chat.server.stream;

/**
 * AG-UI 协议事件类型（AG-UI EventType 子集，用于 Chat BI 全链路流式编排）。
 *
 * <p>
 * 事件通过 SSE（text/event-stream）下发：SSE {@code event:} 为本枚举名，{@code data:} 为 JSON 载荷。
 * 协议说明见 README「AG-UI 事件协议与 A2UI 组件目录」章节。
 * </p>
 */
public enum AgUiEventType {

    /** run 开始：载荷带 threadId（= chatId） */
    RUN_STARTED,
    /** run 正常结束 */
    RUN_FINISHED,
    /** run 失败：载荷带 code 与 message（真实原因） */
    RUN_ERROR,

    /** 阶段开始：toolCallId、toolCallName（schema_mapping / intent_parse / sql_generate / sql_correct / sql_translate / sql_execute） */
    TOOL_CALL_START,
    /** 阶段增量与元数据：toolCallId、delta、metadata（候选 S2SQL 片段、纠正/翻译结果等） */
    TOOL_CALL_ARGS,
    /** 阶段结束：toolCallId */
    TOOL_CALL_END,

    /** 结构化状态快照：解析完成后的候选列表等全量状态 */
    STATE_SNAPSHOT,
    /** 结构化状态增量：最终 SQL、queryId、执行状态等附加信息（JSON Patch 数组） */
    STATE_DELTA,

    /** 执行结果：toolCallId、content（queryId、行数、列结构） */
    TOOL_CALL_RESULT,

    /** 自定义渲染事件：name 固定为 "a2ui"，value 为 A2UI 消息 */
    CUSTOM,

    /** 大模型文本输出（预留，当前链路不产生） */
    TEXT_MESSAGE_START,
    TEXT_MESSAGE_CONTENT,
    TEXT_MESSAGE_END;

    /** A2UI 渲染 CUSTOM 事件的固定 name */
    public static final String A2UI_CUSTOM_NAME = "a2ui";

    /** 事件信封协议版本 */
    public static final String SCHEMA_VERSION = "1.0";
}
