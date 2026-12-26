package com.tencent.supersonic.chat.server.pojo.session;

/**
 * 会话树节点类型与载荷键常量（issue #75）。
 *
 * <p>
 * 设计原则：只追加，不改写 —— 节点永不 UPDATE/DELETE；变化 = 追加新节点 + 移动 s2_chat_tree.leaf_id。 同父多子即分支（切候选/改 SQL/重试 =
 * 长新分支）。对大模型黑盒：模型视角 = 一次 AG-UI run， workflow 内部过程在 custom 条目里。
 * </p>
 */
public final class ChatNodeTypes {

    private ChatNodeTypes() {}

    // ---------- 节点类型（s2_chat_node.type） ----------
    /** 根节点，每会话一条 */
    public static final String SESSION = "session";
    /** 消息节点（role = system | user | assistant | toolResult），payload 见 MessagePayload 键 */
    public static final String MESSAGE = "message";
    /** supersonic 扩展条目（run / state / candidate / a2ui / ui-action / summary / context_edit） */
    public static final String CUSTOM = "custom";
    /** 换模型时追加（run 内模型信息同时在 custom:run 里） */
    public static final String MODEL_CHANGE = "model_change";
    /** 换思考档时追加 */
    public static final String THINKING_LEVEL_CHANGE = "thinking_level_change";
    /** 上下文编辑：本期只定义类型常量，不实现 */
    public static final String CONTEXT_EDIT = "context_edit";

    // ---------- message.role ----------
    public static final String ROLE_SYSTEM = "system";
    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";
    public static final String ROLE_TOOL_RESULT = "toolResult";

    // ---------- content block.type ----------
    public static final String BLOCK_TEXT = "text";
    public static final String BLOCK_THINKING = "thinking";
    public static final String BLOCK_TOOL_CALL = "toolCall";

    // ---------- custom.customType ----------
    public static final String CUSTOM_RUN = "run";
    public static final String CUSTOM_STATE = "state";
    /** 渲染子集 + parseId 引旧表兜底（决策 2） */
    public static final String CUSTOM_CANDIDATE = "candidate";
    public static final String CUSTOM_A2UI = "a2ui";
    /** fork 触发器：parent = 当前 leaf，leaf 移动后触发新 run */
    public static final String CUSTOM_UI_ACTION = "ui-action";
    /** 本期只定义类型常量，不实现（决策 3） */
    public static final String CUSTOM_SUMMARY = "summary";
    /** 本期只定义类型常量，不实现（决策 3） */
    public static final String CUSTOM_CONTEXT_EDIT = "context_edit";

    // ---------- custom:run.phase ----------
    public static final String RUN_STARTED = "started";
    public static final String RUN_FINISHED = "finished";
    public static final String RUN_ERROR = "error";

    // ---------- custom:ui-action.action ----------
    public static final String ACTION_SWITCH_CANDIDATE = "switch_candidate";
    public static final String ACTION_CORRECT_SQL = "correct_sql";
    public static final String ACTION_RETRY = "retry";
    public static final String ACTION_FEEDBACK = "feedback";

    // ---------- a2ui op（由官方 v1.0 信封的 message key 映射） ----------
    public static final String A2UI_CREATE_SURFACE = "create_surface";
    public static final String A2UI_UPDATE_DATA_MODEL = "update_data_model";
    public static final String A2UI_UPDATE_COMPONENTS = "update_components";
    public static final String A2UI_REPLACE = "replace";

    // ---------- 通用载荷键 ----------
    public static final String KEY_CUSTOM_TYPE = "customType";
    public static final String KEY_RUN_ID = "runId";
    public static final String KEY_PARENT_LEAF = "fromLeaf";
    public static final String KEY_QUERY_ID = "queryId";
    public static final String KEY_COST_MS = "costMs";
    public static final String KEY_ERROR = "error";
    public static final String KEY_ERROR_CODE = "code";
    public static final String KEY_ERROR_MESSAGE = "message";
    public static final String KEY_ERROR_STAGE = "stage";
    public static final String KEY_MODEL = "model";
    public static final String KEY_THINKING_LEVEL = "thinkingLevel";
    public static final String KEY_PROMPT_REF = "promptRef";
    public static final String KEY_PROMPT_HASH = "promptHash";

    // ---------- system-reminder（动态召回内嵌最新 user 消息，不动历史前缀，决策 6/原则 4） ----------
    public static final String SYSTEM_REMARKER_OPEN = "<system-reminder>";
    public static final String SYSTEM_REMARKER_CLOSE = "</system-reminder>";
}
