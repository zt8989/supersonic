package com.tencent.supersonic.chat.server.stream;

import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatNodeDO;
import com.tencent.supersonic.chat.server.pojo.session.ChatNodeTypes;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.ChatSessionTreeService;
import com.tencent.supersonic.chat.server.service.impl.AgentSystemMessageBuilder;
import com.tencent.supersonic.common.pojo.ChatApp;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.chat.parser.llm.OnePassSCSqlGenStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 会话树写入路径记录器单测（issue #75 fork 场景）：switch_candidate / correct_sql / retry ui-action、 system hash
 * 变更检测、多候选 3 分支、run:error 落真实原因、开关关闭 no-op。
 */
class SessionTreeRecorderTest {

    private ChatSessionTreeService treeService;
    private AgentService agentService;
    private SessionTreeRecorder recorder;
    private User user;

    @BeforeEach
    void setUp() throws Exception {
        treeService = mock(ChatSessionTreeService.class);
        agentService = mock(AgentService.class);
        recorder = new SessionTreeRecorder();
        setField(recorder, "chatSessionTreeService", treeService);
        setField(recorder, "agentService", agentService);
        setField(recorder, "agentSystemMessageBuilder", new AgentSystemMessageBuilder());
        setField(recorder, "enabled", true);
        user = new User();
        user.setName("e2e_bot");
        // appendNode 生产实现必返非空节点（记录器会用返回值 id 做 promptRef）
        Mockito.when(treeService.appendNode(any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    ChatNodeDO n = new ChatNodeDO();
                    n.setId("n" + System.nanoTime());
                    n.setChatId(1L);
                    n.setSeq(1L);
                    Object typeArg = inv.getArgument(3);
                    n.setType(typeArg == null ? null : String.valueOf(typeArg));
                    n.setPayload("{}");
                    return n;
                });
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static ChatNodeDO node(String type, Map<String, Object> payload) {
        ChatNodeDO node = new ChatNodeDO();
        node.setId("node-" + System.nanoTime());
        node.setChatId(1L);
        node.setSeq(1L);
        node.setType(type);
        node.setPayload(com.tencent.supersonic.common.util.JsonUtil.toString(payload));
        return node;
    }

    private static Agent agentWithPrompt(String prompt) {
        Agent agent = new Agent();
        agent.setId(6);
        agent.setName("e2e助理");
        ChatApp chatApp = new ChatApp();
        chatApp.setPrompt(prompt);
        agent.setChatAppConfig(
                new LinkedHashMap<>(Map.of(OnePassSCSqlGenStrategy.APP_KEY, chatApp)));
        return agent;
    }

    @Test
    void correctSqlRunAppendsUiActionThenSystemThenRunStarted() {
        when(agentService.getAgent(6)).thenReturn(agentWithPrompt("提示词v1"));
        // 活跃链为空：system 必须首落
        when(treeService.getActiveChain(1L)).thenReturn(new ArrayList<>());
        when(treeService.getTree(1L)).thenReturn(null);
        when(treeService.getActiveChainForward(1L)).thenReturn(new ArrayList<>());

        recorder.onRunStart(1L, 6, "run-1", 100L, null, null, "UPDATE s2sql SET x=1", null, user);

        InOrder inOrder = Mockito.inOrder(treeService);
        // 1) ui-action correct_sql（fork 触发器）
        ArgumentCaptor<Map<String, Object>> uiActionCaptor = ArgumentCaptor.forClass(Map.class);
        inOrder.verify(treeService).appendNode(eq(1L), eq("run-1"), isNull(), eq("custom"),
                uiActionCaptor.capture(), any());
        Map<String, Object> uiAction = uiActionCaptor.getValue();
        assertEquals(ChatNodeTypes.CUSTOM_UI_ACTION, uiAction.get("customType"));
        assertEquals(ChatNodeTypes.ACTION_CORRECT_SQL, uiAction.get("action"));
        assertEquals("UPDATE s2sql SET x=1", uiAction.get("sql"));
        // 2) system 消息（首个 run 必落，决策 6）
        ArgumentCaptor<Map<String, Object>> systemCaptor = ArgumentCaptor.forClass(Map.class);
        inOrder.verify(treeService).appendNode(eq(1L), isNull(), isNull(), eq("message"),
                systemCaptor.capture(), any());
        assertEquals("system", systemCaptor.getValue().get("role"));
        // 3) run:started
        ArgumentCaptor<Map<String, Object>> runCaptor = ArgumentCaptor.forClass(Map.class);
        inOrder.verify(treeService).appendNode(eq(1L), eq("run-1"), isNull(), eq("custom"),
                runCaptor.capture(), any());
        assertEquals(ChatNodeTypes.CUSTOM_RUN, runCaptor.getValue().get("customType"));
        assertEquals(ChatNodeTypes.RUN_STARTED, runCaptor.getValue().get("phase"));
    }

    /**
     * item 58：超长 editedStatement 截断后 correct_sql ui-action 节点仍写入， payload 带截断标记与
     * truncated=true（不因超长 payload 写库失败被 onRunStart 静默吞掉）
     */
    @Test
    void overlongEditedStatementTruncatedInUiActionPayloadWithMarker() {
        when(agentService.getAgent(6)).thenReturn(null);
        when(treeService.getActiveChain(1L)).thenReturn(new ArrayList<>());
        when(treeService.getTree(1L)).thenReturn(null);
        when(treeService.getActiveChainForward(1L)).thenReturn(new ArrayList<>());

        String overlong = "SELECT "
                + "a".repeat(ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH + 1);
        recorder.onRunStart(1L, 6, "run-cut", 100L, null, null, overlong, null, user);

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(treeService, Mockito.times(2)).appendNode(eq(1L), eq("run-cut"), isNull(),
                eq("custom"), captor.capture(), any());
        Map<String, Object> payload = captor.getAllValues().get(0);
        assertEquals(ChatNodeTypes.CUSTOM_UI_ACTION, payload.get("customType"));
        assertEquals(ChatNodeTypes.ACTION_CORRECT_SQL, payload.get("action"));
        String sql = (String) payload.get("sql");
        assertTrue(sql.startsWith("SELECT "));
        assertTrue(sql.length() <= ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH,
                "截断产物必须满足硬上限");
        assertTrue(sql.contains("[server-truncated]"));
        assertEquals(Boolean.TRUE, payload.get("truncated"));
    }

    /**
     * item 58（review MEDIUM-1）：run() 已截断的文本二次进入 recorder 时不得二次截断/改写 marker—— sql 保持原文与首次
     * marker（原始长度仍为真值），且 truncated=true 不被长度判定漏标
     */
    @Test
    void preTruncatedEditedStatementRecordedVerbatimWithTruncatedFlagKept() {
        when(agentService.getAgent(6)).thenReturn(null);
        when(treeService.getActiveChain(1L)).thenReturn(new ArrayList<>());
        when(treeService.getTree(1L)).thenReturn(null);
        when(treeService.getActiveChainForward(1L)).thenReturn(new ArrayList<>());

        int originalLength = 9000;
        String original = "SELECT " + "a".repeat(originalLength - 7);
        String product = ChatStreamReq.limitEditedStatement(original);
        assertTrue(product.length() <= ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH);

        recorder.onRunStart(1L, 6, "run-precut", 100L, null, null, product, null, user);

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(treeService, Mockito.times(2)).appendNode(eq(1L), eq("run-precut"), isNull(),
                eq("custom"), captor.capture(), any());
        Map<String, Object> payload = captor.getAllValues().get(0);
        // 不二次截断：sql 原样保留（含首次 marker，原始长度仍为真值）
        assertEquals(product, payload.get("sql"));
        assertTrue(((String) payload.get("sql")).contains("原始长度 " + originalLength + " 字符"));
        assertEquals(Boolean.TRUE, payload.get("truncated"), "预截断文本二次进入不得丢失 truncated 标记");
    }

    /** item 58：等于上限的 editedStatement 原样写入，不标记 truncated（边界不变行为） */
    @Test
    void editedStatementAtLimitRecordedVerbatimWithoutTruncatedFlag() {
        when(agentService.getAgent(6)).thenReturn(null);
        when(treeService.getActiveChain(1L)).thenReturn(new ArrayList<>());
        when(treeService.getTree(1L)).thenReturn(null);
        when(treeService.getActiveChainForward(1L)).thenReturn(new ArrayList<>());

        String boundary = "SELECT " + "a".repeat(ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH - 7);
        recorder.onRunStart(1L, 6, "run-limit", 100L, null, null, boundary, null, user);

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(treeService, Mockito.times(2)).appendNode(eq(1L), eq("run-limit"), isNull(),
                eq("custom"), captor.capture(), any());
        Map<String, Object> payload = captor.getAllValues().get(0);
        assertEquals(boundary, payload.get("sql"));
        assertFalse(payload.containsKey("truncated"));
    }

    /** item 58：forwardedProps.uiAction.sql 入口同样受服务端长度上限约束（超限截断+标记） */
    @Test
    void uiActionSqlFromForwardedPropsAlsoTruncated() {
        when(agentService.getAgent(6)).thenReturn(null);
        when(treeService.getActiveChain(1L)).thenReturn(new ArrayList<>());
        when(treeService.getTree(1L)).thenReturn(null);
        when(treeService.getActiveChainForward(1L)).thenReturn(new ArrayList<>());

        Map<String, Object> forwardedProps = new LinkedHashMap<>();
        forwardedProps.put("uiAction", Map.of("action", ChatNodeTypes.ACTION_CORRECT_SQL, "sql",
                "SELECT " + "a".repeat(ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH + 1)));
        recorder.onRunStart(1L, 6, "run-uiact", 100L, null, "问题", null, forwardedProps, user);

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(treeService, Mockito.times(2)).appendNode(eq(1L), eq("run-uiact"), isNull(),
                eq("custom"), captor.capture(), any());
        Map<String, Object> payload = captor.getAllValues().get(0);
        String sql = (String) payload.get("sql");
        assertTrue(sql.contains("[server-truncated]"));
        assertEquals(Boolean.TRUE, payload.get("truncated"));
    }

    @Test
    void switchCandidateRunAppendsSwitchUiActionWithParseId() {
        when(agentService.getAgent(6)).thenReturn(null);
        when(treeService.getActiveChain(1L)).thenReturn(new ArrayList<>());
        when(treeService.getTree(1L)).thenReturn(null);
        when(treeService.getActiveChainForward(1L)).thenReturn(new ArrayList<>());

        recorder.onRunStart(1L, 6, "run-2", 100L, 2, null, null, null, user);

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(treeService, Mockito.times(2)).appendNode(eq(1L), eq("run-2"), isNull(),
                eq("custom"), captor.capture(), any());
        Map<String, Object> payload = captor.getAllValues().get(0);
        assertEquals(ChatNodeTypes.CUSTOM_UI_ACTION, payload.get("customType"));
        assertEquals(ChatNodeTypes.ACTION_SWITCH_CANDIDATE, payload.get("action"));
        assertEquals(2L, payload.get("candidateId"));
    }

    @Test
    void retryUiActionFromForwardedPropsForksOnErrorNode() {
        when(agentService.getAgent(6)).thenReturn(null);
        when(treeService.getActiveChain(1L)).thenReturn(new ArrayList<>());
        when(treeService.getTree(1L)).thenReturn(null);
        when(treeService.getActiveChainForward(1L)).thenReturn(new ArrayList<>());

        Map<String, Object> forwardedProps = new LinkedHashMap<>();
        forwardedProps.put("uiAction", Map.of("action", "retry"));
        recorder.onRunStart(1L, 6, "run-3", 100L, null, "重新提问", null, forwardedProps, user);

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(treeService, Mockito.times(2)).appendNode(eq(1L), eq("run-3"), isNull(),
                eq("custom"), captor.capture(), any());
        assertEquals(ChatNodeTypes.ACTION_RETRY, captor.getAllValues().get(0).get("action"));
    }

    @Test
    void systemMessageSkippedWhenHashUnchanged() {
        Agent agent = agentWithPrompt("提示词v1");
        when(agentService.getAgent(6)).thenReturn(agent);
        // 活跃链最新 system 节点 hash 相同 → 不再追加 system
        Map<String, Object> systemPayload =
                new AgentSystemMessageBuilder().buildSystemPayload(agent, null);
        ChatNodeDO systemNode = node("message", systemPayload);
        when(treeService.getActiveChain(1L)).thenReturn(new ArrayList<>(List.of(systemNode)));
        when(treeService.getTree(1L)).thenReturn(null);
        when(treeService.getActiveChainForward(1L)).thenReturn(new ArrayList<>());

        recorder.onRunStart(1L, 6, "run-4", 100L, null, "问题", null, null, user);

        verify(treeService, never()).appendNode(eq(1L), isNull(), isNull(), eq("message"), any(),
                any());
        ArgumentCaptor<Map<String, Object>> runCaptor = ArgumentCaptor.forClass(Map.class);
        verify(treeService, times(1)).appendNode(eq(1L), eq("run-4"), isNull(), eq("custom"),
                runCaptor.capture(), any());
        Map<String, Object> runPayload = runCaptor.getValue();
        assertEquals(systemNode.getId(), runPayload.get("promptRef"));
        assertEquals(systemPayload.get("hash"), runPayload.get("promptHash"));
    }

    @Test
    void stateSnapshotCreatesStateAndThreeCandidateBranches() {
        ChatParseResp parseResp = new ChatParseResp(100L);
        for (int i = 1; i <= 3; i++) {
            SemanticParseInfo info = new SemanticParseInfo();
            info.setId(i);
            info.setScore(1.0 - i * 0.1);
            parseResp.getSelectedParses().add(info);
        }
        ChatNodeDO stateNode = node("custom", new LinkedHashMap<>());
        when(treeService.appendNode(eq(1L), eq("run-5"), isNull(), eq("custom"), any(), any()))
                .thenReturn(stateNode);

        recorder.onStateSnapshot(1L, "run-5", parseResp, user);

        // state 节点：parent=null，appendNode 推进 leaf
        ArgumentCaptor<Map<String, Object>> stateCaptor = ArgumentCaptor.forClass(Map.class);
        verify(treeService, times(1)).appendNode(eq(1L), eq("run-5"), isNull(), eq("custom"),
                stateCaptor.capture(), any());
        Map<String, Object> statePayload = stateCaptor.getValue();
        assertEquals(ChatNodeTypes.CUSTOM_STATE, statePayload.get("customType"));
        assertEquals(List.of(1L, 2L, 3L),
                ((Map<?, ?>) statePayload.get("snapshot")).get("candidates"));
        assertEquals(1L, ((Map<?, ?>) statePayload.get("snapshot")).get("top1"));

        // top1 候选：parent=state 节点，appendNode（活跃链在 top1 之后继续）
        ArgumentCaptor<Map<String, Object>> top1Captor = ArgumentCaptor.forClass(Map.class);
        verify(treeService, times(1)).appendNode(eq(1L), eq("run-5"), eq(stateNode.getId()),
                eq("custom"), top1Captor.capture(), any());
        assertEquals(ChatNodeTypes.CUSTOM_CANDIDATE, top1Captor.getValue().get("customType"));
        assertEquals(1L, top1Captor.getValue().get("candidateId"));

        // 其余候选：appendBranchNode 分支（不动 leaf）
        verify(treeService, times(2)).appendBranchNode(eq(1L), eq("run-5"), eq(stateNode.getId()),
                eq("custom"), any(), any());
    }

    @Test
    void runErrorNodeCarriesRealCause() {
        recorder.onRunError(1L, "run-6", "execute_failed", "ORA-32034 real cause", "sql_execute",
                100L, user);
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(treeService, times(1)).appendNode(eq(1L), eq("run-6"), isNull(), eq("custom"),
                captor.capture(), any());
        Map<String, Object> payload = captor.getValue();
        assertEquals(ChatNodeTypes.CUSTOM_RUN, payload.get("customType"));
        assertEquals(ChatNodeTypes.RUN_ERROR, payload.get("phase"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = (Map<String, Object>) payload.get("error");
        assertEquals("execute_failed", error.get("code"));
        assertEquals("ORA-32034 real cause", error.get("message"));
        assertEquals("sql_execute", error.get("stage"));
    }

    @Test
    void disabledFlagIsNoOp() throws Exception {
        setField(recorder, "enabled", false);
        recorder.onRunStart(1L, 6, "run-7", 100L, null, "问题", null, null, user);
        recorder.onRunError(1L, "run-7", "code", "msg", null, 100L, user);
        Mockito.verifyNoInteractions(treeService);
    }

    @Test
    void a2uiMessageMappedToA2uiNode() {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("version", "1.0");
        envelope.put("createSurface", Map.of("surfaceId", "chat_100"));
        recorder.onA2uiMessage(1L, "run-8", envelope, user);
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(treeService, times(1)).appendNode(eq(1L), eq("run-8"), isNull(), eq("custom"),
                captor.capture(), any());
        Map<String, Object> payload = captor.getValue();
        assertEquals(ChatNodeTypes.CUSTOM_A2UI, payload.get("customType"));
        assertEquals(ChatNodeTypes.A2UI_CREATE_SURFACE, payload.get("op"));
        assertEquals("chat_100", payload.get("surfaceId"));
        assertTrue(payload.containsKey("body"));
    }
}
