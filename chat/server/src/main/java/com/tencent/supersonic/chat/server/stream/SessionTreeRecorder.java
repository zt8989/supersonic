package com.tencent.supersonic.chat.server.stream;

import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatNodeDO;
import com.tencent.supersonic.chat.server.pojo.session.ChatNodeTypes;
import com.tencent.supersonic.chat.server.pojo.session.SessionNodePayloads;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.ChatSessionTreeService;
import com.tencent.supersonic.chat.server.service.impl.AgentSystemMessageBuilder;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.util.JsonUtil;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SqlInfo;
import com.tencent.supersonic.headless.chat.parser.llm.LlmCallMetaCollector;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话树写入路径记录器（issue #75）：ChatStreamServiceImpl 事件编排处同步 append—— RUN_STARTED→run 条目； 解析完成→assistant
 * 消息（meta 来自 LlmCallMetaCollector，流中逐字只走 SSE 不落库，流结束整段落一条）； 候选→candidate（每候选一个分支节点， parent=state
 * 节点）；STATE_*→state；a2ui 消息→a2ui； 工具结果→toolResult；终态→run:finished/error。用户动作→ui-action→leaf 移动→新
 * run。
 *
 * <p>
 * 功能开关 chat.session.tree.enabled（默认 true）：关闭时全部方法 no-op。记录器任何异常只记日志， 不影响流式主链路（AG-UI
 * 流协议不变，本类只做持久层追加）。 runId 幂等沿用 ChatStreamServiceImpl 现有机制。
 * </p>
 */
@Service
@Slf4j
public class SessionTreeRecorder {

    @Value("${chat.session.tree.enabled:true}")
    private boolean enabled = true;

    @Autowired
    private ChatSessionTreeService chatSessionTreeService;

    @Autowired
    private AgentService agentService;

    @Autowired
    private AgentSystemMessageBuilder agentSystemMessageBuilder;

    /** 在途 run 状态：runId → start/chatId/queryId（run 结束清理） */
    private final ConcurrentHashMap<String, RunState> runStates = new ConcurrentHashMap<>();

    private static class RunState {
        final long startMs = System.currentTimeMillis();
        volatile Long queryId;
    }

    public boolean isEnabled() {
        return enabled;
    }

    // ---------- run 开始（fork 语义：ui-action → system 检测 → run:started） ----------
    public void onRunStart(Long chatId, Integer agentId, String runId, Long queryId,
            Integer parseId, String queryText, String editedStatement,
            Map<String, Object> forwardedProps, User user) {
        if (!enabled || chatId == null) {
            return;
        }
        try {
            RunState state = new RunState();
            state.queryId = queryId;
            runStates.put(runId, state);

            Agent agent = agentId == null ? null : agentService.getAgent(agentId);
            chatSessionTreeService.ensureSession(chatId,
                    agentId == null ? null : agentId.longValue(),
                    agent == null ? null : agent.getName(), user == null ? null : user.getName());

            // 用户动作 → ui-action（fork 触发器：parent=当前 leaf，leaf 移动后触发新 run）
            appendUiAction(chatId, runId, queryId, parseId, queryText, editedStatement,
                    forwardedProps, user);

            // system 消息变更检测 = hash 对比活跃链最新 system 消息（决策 6）；相同不追加，
            // run 条目带 promptRef 指向活跃链最新 system 节点
            Map<String, Object> systemPayload =
                    agentSystemMessageBuilder.buildSystemPayload(agent, modelKeyOf(agent));
            String systemHash = String.valueOf(systemPayload.get("hash"));
            ChatNodeDO latestSystem = latestSystemNode(chatId);
            String promptRef = null;
            if (latestSystem == null || !systemHash.equals(systemHashOf(latestSystem))) {
                ChatNodeDO systemNode = chatSessionTreeService.appendNode(chatId, null, null,
                        ChatNodeTypes.MESSAGE, systemPayload, user == null ? null : user.getName());
                promptRef = systemNode.getId();
            } else {
                promptRef = latestSystem.getId();
            }

            // 模型/思考档变化检测 → model_change / thinking_level_change 节点
            appendModelChangeIfNeeded(chatId, runId, agent, promptRef, systemHash, user);

            boolean fromLeaf = !"session".equals(String.valueOf(currentLeafType(chatId)));
            Map<String, Object> runPayload = SessionNodePayloads.runStarted(runId, fromLeaf,
                    modelKeyOf(agent), thinkingLevelOf(agent), promptRef, systemHash, queryId);
            chatSessionTreeService.appendNode(chatId, runId, null, ChatNodeTypes.CUSTOM, runPayload,
                    user == null ? null : user.getName());
        } catch (Exception e) {
            log.warn("session tree onRunStart failed, chatId:{}, runId:{}", chatId, runId, e);
        }
    }

    // ---------- 用户问题（两个 text 块：问题 + system-reminder；前端只渲染问题块） ----------
    public void onUserMessage(Long chatId, String runId, String queryText, String systemReminder,
            User user) {
        if (!enabled || chatId == null || StringUtils.isBlank(queryText)) {
            return;
        }
        try {
            chatSessionTreeService.appendNode(chatId, runId, null, ChatNodeTypes.MESSAGE,
                    SessionNodePayloads.userMessage(queryText, systemReminder),
                    user == null ? null : user.getName());
        } catch (Exception e) {
            log.warn("session tree onUserMessage failed, chatId:{}, runId:{}", chatId, runId, e);
        }
    }

    // ---------- assistant（一次 LLM 调用；流中逐字只走 SSE 不落库，流结束整段落一条） ----------
    public void onAssistantParse(Long chatId, String runId, ChatParseResp parseResp, User user) {
        if (!enabled || chatId == null || parseResp == null
                || CollectionUtils.isEmpty(parseResp.getSelectedParses())) {
            return;
        }
        try {
            SemanticParseInfo top1 = parseResp.getSelectedParses().get(0);
            String thought = top1Thought(top1);
            String parsedS2SQL = top1SqlInfo(top1, SqlInfo::getParsedS2SQL);
            List<LlmCallMetaCollector.CallMeta> metas =
                    LlmCallMetaCollector.drain(parseResp.getQueryId());
            // 已知取舍：self-consistency 多路调用逐一落库过重，取首路 meta 作为本条 assistant 的代表；
            // 拿不到的字段省略，不造数（决策 6/设计原则 4）
            Map<String, Object> meta = metas.isEmpty() ? new LinkedHashMap<>()
                    : SessionNodePayloads.assistantMeta(metas.get(0).getProvider(),
                            metas.get(0).getModelName(), metas.get(0).getThinkingLevel(),
                            metas.get(0).getTemperature(), metas.get(0).getInputTokens(),
                            metas.get(0).getOutputTokens(), metas.get(0).getTotalTokens(),
                            metas.get(0).getCostMs());
            Map<String, Object> toolArgs = new LinkedHashMap<>();
            if (StringUtils.isNotBlank(parsedS2SQL)) {
                toolArgs.put("parsedS2SQL", parsedS2SQL);
            }
            Map<String, Object> payload = SessionNodePayloads.assistantMessage("assistant-" + runId,
                    "sql_generate", thought,
                    StringUtils.isBlank(parsedS2SQL) ? null : "sql_generate-" + runId,
                    "sql_generate", toolArgs, meta);
            chatSessionTreeService.appendNode(chatId, runId, null, ChatNodeTypes.MESSAGE, payload,
                    user == null ? null : user.getName());
        } catch (Exception e) {
            log.warn("session tree onAssistantParse failed, chatId:{}, runId:{}", chatId, runId, e);
        }
    }

    // ---------- STATE_* → state；候选 → candidate（每候选一个分支节点，parent=state 节点） ----------
    public void onStateSnapshot(Long chatId, String runId, ChatParseResp parseResp, User user) {
        if (!enabled || chatId == null || parseResp == null
                || CollectionUtils.isEmpty(parseResp.getSelectedParses())) {
            return;
        }
        try {
            List<SemanticParseInfo> candidates = parseResp.getSelectedParses();
            Map<String, Object> snapshot = new LinkedHashMap<>();
            List<Long> candidateIds = new ArrayList<>();
            for (SemanticParseInfo info : candidates) {
                if (info != null && info.getId() != null) {
                    candidateIds.add(info.getId().longValue());
                }
            }
            snapshot.put("candidates", candidateIds);
            snapshot.put("top1", candidateIds.isEmpty() ? null : candidateIds.get(0));
            if (parseResp.getQueryId() != null) {
                snapshot.put(ChatNodeTypes.KEY_QUERY_ID, parseResp.getQueryId());
            }
            ChatNodeDO stateNode = chatSessionTreeService.appendNode(chatId, runId, null,
                    ChatNodeTypes.CUSTOM, SessionNodePayloads.state(snapshot),
                    user == null ? null : user.getName());

            for (int i = 0; i < candidates.size(); i++) {
                SemanticParseInfo info = candidates.get(i);
                if (info == null) {
                    continue;
                }
                Map<String, Object> payload = candidatePayload(info);
                if (i == 0) {
                    // top1：活跃链在 top1 候选之后继续（toolResult/a2ui 挂其下）
                    chatSessionTreeService.appendNode(chatId, runId, stateNode.getId(),
                            ChatNodeTypes.CUSTOM, payload, user == null ? null : user.getName());
                } else {
                    chatSessionTreeService.appendBranchNode(chatId, runId, stateNode.getId(),
                            ChatNodeTypes.CUSTOM, payload, user == null ? null : user.getName());
                }
            }
        } catch (Exception e) {
            log.warn("session tree onStateSnapshot failed, chatId:{}, runId:{}", chatId, runId, e);
        }
    }

    // ---------- 工具结果 → toolResult ----------
    public void onToolResult(Long chatId, String runId, String toolCallId, String name,
            String status, Object output, Long costMs, User user) {
        if (!enabled || chatId == null) {
            return;
        }
        try {
            chatSessionTreeService.appendNode(chatId, runId, null, ChatNodeTypes.MESSAGE,
                    SessionNodePayloads.toolResult(toolCallId, name, status, output, costMs),
                    user == null ? null : user.getName());
        } catch (Exception e) {
            log.warn("session tree onToolResult failed, chatId:{}, runId:{}", chatId, runId, e);
        }
    }

    // ---------- a2ui 消息 → a2ui 节点（重建重放用） ----------
    public void onA2uiMessage(Long chatId, String runId, Map<String, Object> envelope, User user) {
        if (!enabled || chatId == null || envelope == null) {
            return;
        }
        try {
            String op = null;
            Map<String, Object> body = null;
            String surfaceId = null;
            for (Map.Entry<String, Object> entry : envelope.entrySet()) {
                String key = entry.getKey();
                if ("version".equals(key) || !(entry.getValue() instanceof Map)) {
                    continue;
                }
                op = a2uiOpOf(key);
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = (Map<String, Object>) entry.getValue();
                body = payload;
                Object sid = payload.get("surfaceId");
                surfaceId = sid == null ? null : String.valueOf(sid);
                break;
            }
            if (op == null) {
                return;
            }
            chatSessionTreeService.appendNode(chatId, runId, null, ChatNodeTypes.CUSTOM,
                    SessionNodePayloads.a2ui(op, surfaceId, body),
                    user == null ? null : user.getName());
        } catch (Exception e) {
            log.warn("session tree onA2uiMessage failed, chatId:{}, runId:{}", chatId, runId, e);
        }
    }

    // ---------- 终态 → run:finished / run:error ----------
    public void onRunFinished(Long chatId, String runId, Long queryId, User user) {
        if (!enabled || chatId == null) {
            return;
        }
        try {
            RunState state = runStates.remove(runId);
            long costMs = state == null ? 0L : System.currentTimeMillis() - state.startMs;
            chatSessionTreeService.appendNode(chatId, runId, null, ChatNodeTypes.CUSTOM,
                    SessionNodePayloads.runFinished(runId, costMs,
                            queryId != null ? queryId : state == null ? null : state.queryId),
                    user == null ? null : user.getName());
        } catch (Exception e) {
            log.warn("session tree onRunFinished failed, chatId:{}, runId:{}", chatId, runId, e);
        }
    }

    public void onRunError(Long chatId, String runId, String code, String message, String stage,
            Long queryId, User user) {
        if (!enabled || chatId == null) {
            return;
        }
        try {
            RunState state = runStates.remove(runId);
            chatSessionTreeService.appendNode(chatId, runId, null, ChatNodeTypes.CUSTOM,
                    SessionNodePayloads.runError(runId, code, message, stage,
                            queryId != null ? queryId : state == null ? null : state.queryId),
                    user == null ? null : user.getName());
        } catch (Exception e) {
            log.warn("session tree onRunError failed, chatId:{}, runId:{}", chatId, runId, e);
        }
    }

    // ---------- 私有辅助 ----------
    private void appendUiAction(Long chatId, String runId, Long queryId, Integer parseId,
            String queryText, String editedStatement, Map<String, Object> forwardedProps,
            User user) {
        Map<String, Object> payload = null;
        // 显式 ui-action 契约（前端交互后置，本期 retry/feedback 由 forwardedProps.uiAction 传入）
        if (forwardedProps != null && forwardedProps.get("uiAction") instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> action = (Map<String, Object>) forwardedProps.get("uiAction");
            payload = uiActionFrom(action);
        } else if (StringUtils.isNotBlank(editedStatement)) {
            // 修正 S2SQL 重新执行（聊天 UI 现有入口）
            payload = SessionNodePayloads.uiAction(ChatNodeTypes.ACTION_CORRECT_SQL, null,
                    editedStatement, null);
        } else if (queryId != null && parseId != null && StringUtils.isBlank(queryText)) {
            // 切换候选 run（聊天 UI 现有入口：入参只带 parseId，服务端取回已落库解析再执行）
            payload = SessionNodePayloads.uiAction(ChatNodeTypes.ACTION_SWITCH_CANDIDATE,
                    parseId.longValue(), null, null);
        }
        if (payload != null) {
            chatSessionTreeService.appendNode(chatId, runId, null, ChatNodeTypes.CUSTOM, payload,
                    user == null ? null : user.getName());
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> uiActionFrom(Map<String, Object> action) {
        String name = String.valueOf(action.getOrDefault("action", ""));
        Long candidateId = action.get("candidateId") instanceof Number
                ? ((Number) action.get("candidateId")).longValue()
                : null;
        String sql = action.get("sql") == null ? null : String.valueOf(action.get("sql"));
        Double score =
                action.get("score") instanceof Number ? ((Number) action.get("score")).doubleValue()
                        : null;
        return SessionNodePayloads.uiAction(name, candidateId, sql, score);
    }

    private void appendModelChangeIfNeeded(Long chatId, String runId, Agent agent, String promptRef,
            String systemHash, User user) {
        String modelKey = modelKeyOf(agent);
        String thinkingLevel = thinkingLevelOf(agent);
        // 与活跃链最近一次 run 条目的 model/thinkingLevel 对比
        List<ChatNodeDO> chain = chatSessionTreeService.getActiveChainForward(chatId);
        String lastModelKey = null;
        String lastThinkingLevel = null;
        for (int i = chain.size() - 1; i >= 0; i--) {
            ChatNodeDO node = chain.get(i);
            if (!ChatNodeTypes.CUSTOM.equals(node.getType())) {
                continue;
            }
            Map<String, Object> payload = JsonUtil.toObject(node.getPayload(), Map.class);
            if (payload == null || !ChatNodeTypes.CUSTOM_RUN
                    .equals(String.valueOf(payload.get(ChatNodeTypes.KEY_CUSTOM_TYPE)))) {
                continue;
            }
            lastModelKey = payload.get(ChatNodeTypes.KEY_MODEL) == null ? null
                    : String.valueOf(payload.get(ChatNodeTypes.KEY_MODEL));
            lastThinkingLevel = payload.get(ChatNodeTypes.KEY_THINKING_LEVEL) == null ? null
                    : String.valueOf(payload.get(ChatNodeTypes.KEY_THINKING_LEVEL));
            break;
        }
        if (modelKey != null && !modelKey.equals(lastModelKey)) {
            Map<String, Object> change = new LinkedHashMap<>();
            change.put(ChatNodeTypes.KEY_CUSTOM_TYPE, ChatNodeTypes.MODEL_CHANGE);
            change.put("from", lastModelKey);
            change.put("to", modelKey);
            chatSessionTreeService.appendNode(chatId, null, null, ChatNodeTypes.MODEL_CHANGE,
                    change, user == null ? null : user.getName());
        }
        if (thinkingLevel != null && !thinkingLevel.equals(lastThinkingLevel)) {
            Map<String, Object> change = new LinkedHashMap<>();
            change.put(ChatNodeTypes.KEY_CUSTOM_TYPE, ChatNodeTypes.THINKING_LEVEL_CHANGE);
            change.put("from", lastThinkingLevel);
            change.put("to", thinkingLevel);
            chatSessionTreeService.appendNode(chatId, null, null,
                    ChatNodeTypes.THINKING_LEVEL_CHANGE, change,
                    user == null ? null : user.getName());
        }
    }

    private ChatNodeDO latestSystemNode(Long chatId) {
        List<ChatNodeDO> chain = chatSessionTreeService.getActiveChain(chatId);
        for (ChatNodeDO node : chain) {
            if (ChatNodeTypes.MESSAGE.equals(node.getType())) {
                Map<String, Object> payload = JsonUtil.toObject(node.getPayload(), Map.class);
                if (payload != null && ChatNodeTypes.ROLE_SYSTEM.equals(payload.get("role"))) {
                    return node;
                }
            }
        }
        return null;
    }

    private String systemHashOf(ChatNodeDO systemNode) {
        try {
            Map<String, Object> payload = JsonUtil.toObject(systemNode.getPayload(), Map.class);
            Object hash = payload == null ? null : payload.get("hash");
            return hash == null ? null : String.valueOf(hash);
        } catch (Exception e) {
            return null;
        }
    }

    private String currentLeafType(Long chatId) {
        var tree = chatSessionTreeService.getTree(chatId);
        if (tree == null || tree.getLeafId() == null) {
            return null;
        }
        ChatNodeDO leaf = chatSessionTreeService.getNode(tree.getLeafId());
        return leaf == null ? null : leaf.getType();
    }

    private String modelKeyOf(Agent agent) {
        if (agent == null || agent.getChatAppConfig() == null) {
            return null;
        }
        ChatApp chatApp = agent.getChatAppConfig().get(
                com.tencent.supersonic.headless.chat.parser.llm.OnePassSCSqlGenStrategy.APP_KEY);
        if (chatApp == null || chatApp.getChatModelConfig() == null) {
            return null;
        }
        String provider = StringUtils.defaultString(chatApp.getChatModelConfig().getProvider());
        String model = StringUtils.defaultString(chatApp.getChatModelConfig().getModelName());
        return provider + "/" + model;
    }

    private String thinkingLevelOf(Agent agent) {
        if (agent == null || agent.getChatAppConfig() == null) {
            return null;
        }
        ChatApp chatApp = agent.getChatAppConfig().get(
                com.tencent.supersonic.headless.chat.parser.llm.OnePassSCSqlGenStrategy.APP_KEY);
        return chatApp == null ? null : chatApp.getThinkingLevel();
    }

    private String top1Thought(SemanticParseInfo top1) {
        try {
            Object context =
                    top1.getProperties() == null ? null : top1.getProperties().get("CONTEXT");
            if (!(context instanceof Map)) {
                return null;
            }
            Object llmResp = ((Map<?, ?>) context).get("llmResp");
            if (!(llmResp instanceof Map)) {
                return null;
            }
            Object thought = ((Map<?, ?>) llmResp).get("thought");
            return thought == null ? null : String.valueOf(thought);
        } catch (Exception e) {
            return null;
        }
    }

    private String top1SqlInfo(SemanticParseInfo top1,
            java.util.function.Function<SqlInfo, String> extractor) {
        SqlInfo sqlInfo = top1.getSqlInfo();
        return sqlInfo == null ? null : extractor.apply(sqlInfo);
    }

    private Map<String, Object> candidatePayload(SemanticParseInfo info) {
        String dataSetName = info.getDataSet() == null ? null : info.getDataSet().getName();
        Long dataSetId = info.getDataSet() == null ? null : info.getDataSet().getId();
        List<String> metrics = new ArrayList<>();
        List<String> dimensions = new ArrayList<>();
        if (info.getElementMatches() != null) {
            for (SchemaElementMatch match : info.getElementMatches()) {
                SchemaElement element = match == null ? null : match.getElement();
                if (element == null || StringUtils.isBlank(element.getName())) {
                    continue;
                }
                String type = element.getType() == null ? "" : element.getType().name();
                if (type.toUpperCase().contains("METRIC")) {
                    metrics.add(element.getName());
                } else if (type.toUpperCase().contains("DIMENSION")) {
                    dimensions.add(element.getName());
                }
            }
        }
        Map<String, Object> dateInfo = new LinkedHashMap<>();
        if (info.getDateInfo() != null) {
            if (StringUtils.isNotBlank(info.getDateInfo().getStartDate())) {
                dateInfo.put("startDate", info.getDateInfo().getStartDate());
            }
            if (StringUtils.isNotBlank(info.getDateInfo().getEndDate())) {
                dateInfo.put("endDate", info.getDateInfo().getEndDate());
            }
        }
        SqlInfo sqlInfo = info.getSqlInfo();
        return SessionNodePayloads.candidate(info.getId() == null ? null : info.getId().longValue(),
                info.getScore(), info.getQueryMode(), dataSetId, dataSetName,
                sqlInfo == null ? null : sqlInfo.getParsedS2SQL(),
                sqlInfo == null ? null : sqlInfo.getCorrectedS2SQL(),
                sqlInfo == null ? null : sqlInfo.getQuerySQL(), metrics.isEmpty() ? null : metrics,
                dimensions.isEmpty() ? null : dimensions, dateInfo.isEmpty() ? null : dateInfo,
                top1Thought(info), info.getId() == null ? null : info.getId().longValue());
    }

    private String a2uiOpOf(String envelopeKey) {
        switch (envelopeKey) {
            case "createSurface":
                return ChatNodeTypes.A2UI_CREATE_SURFACE;
            case "updateDataModel":
                return ChatNodeTypes.A2UI_UPDATE_DATA_MODEL;
            case "updateComponents":
                return ChatNodeTypes.A2UI_UPDATE_COMPONENTS;
            case "replace":
                return ChatNodeTypes.A2UI_REPLACE;
            default:
                return envelopeKey;
        }
    }
}
