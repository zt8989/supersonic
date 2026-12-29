package com.tencent.supersonic.chat.server.service.impl;

import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatQueryDO;
import com.tencent.supersonic.chat.server.pojo.ExecuteContext;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * item 55：execute 链路 ExecuteContext.agent 装配单测。
 *
 * <p>
 * 根因链（e2e session-tree③ correct_sql 未落库）：correct 重执行请求缺 agentId → buildExecuteContext 装配 null agent
 * → SqlExecutor 记忆回写 ExecuteContext.getAgent().getId() NPE。 修复契约：缺 agentId 从已落库
 * query（s2_chat_query.agent_id）反查补齐；仍无法解析时抛明确业务错误， 不允许 null agent 流入执行器（也不静默吞异常）。
 * </p>
 */
class ChatQueryServiceImplExecuteContextTest {

    private ChatManageService chatManageService;
    private AgentService agentService;
    private ChatQueryServiceImpl service;

    @BeforeEach
    void setUp() {
        chatManageService = mock(ChatManageService.class);
        agentService = mock(AgentService.class);
        service = new ChatQueryServiceImpl();
        setField(service, "chatManageService", chatManageService);
        setField(service, "agentService", agentService);
    }

    private static void setField(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ChatExecuteReq correctReexecWithoutAgentId() {
        ChatExecuteReq req = new ChatExecuteReq();
        req.setQueryId(87L);
        req.setParseId(1);
        req.setQueryText("");
        return req;
    }

    /** 补齐路径：请求缺 agentId 时从已落库 query 反查（s2_chat_query.agent_id）装配 agent */
    @Test
    void missingAgentIdIsBackfilledFromStoredQuery() {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setId(1);
        when(chatManageService.getParseInfo(87L, 1)).thenReturn(parseInfo);
        ChatQueryDO storedQuery = new ChatQueryDO();
        storedQuery.setQuestionId(87L);
        storedQuery.setAgentId(6);
        when(chatManageService.getChatQueryDO(87L)).thenReturn(storedQuery);
        Agent agent = new Agent();
        agent.setId(6);
        agent.setName("商务仪");
        when(agentService.getAgent(6)).thenReturn(agent);

        ChatExecuteReq req = correctReexecWithoutAgentId();

        ExecuteContext context = service.buildExecuteContext(req);
        assertNotNull(context.getAgent(), "缺 agentId 的 correct 重执行必须反查补齐 agent，不允许 null");
        assertEquals(6, context.getAgent().getId());
        // 回填请求体：后续链路（日志/记忆回写/会话树）可用同一 agentId
        assertEquals(6, req.getAgentId());
    }

    /** 请求已带 agentId 时直查 agent，不触发反查 */
    @Test
    void presentAgentIdIsUsedWithoutBackfill() {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setId(1);
        when(chatManageService.getParseInfo(87L, 1)).thenReturn(parseInfo);
        Agent agent = new Agent();
        agent.setId(9);
        when(agentService.getAgent(9)).thenReturn(agent);

        ChatExecuteReq req = correctReexecWithoutAgentId();
        req.setAgentId(9);

        ExecuteContext context = service.buildExecuteContext(req);
        assertEquals(9, context.getAgent().getId());
        org.mockito.Mockito.verify(chatManageService, org.mockito.Mockito.never())
                .getChatQueryDO(org.mockito.ArgumentMatchers.any());
    }

    /** null 防御路径：agent 彻底无法解析（存量 query 无记录/无 agent_id）时抛明确业务错误， */
    @Test
    void unresolvableAgentFailsWithClearBusinessErrorInsteadOfNullAgent() {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setId(1);
        when(chatManageService.getParseInfo(87L, 1)).thenReturn(parseInfo);
        when(chatManageService.getChatQueryDO(87L)).thenReturn(null);

        ChatExecuteReq req = correctReexecWithoutAgentId();

        IllegalStateException ex =
                assertThrows(IllegalStateException.class, () -> service.buildExecuteContext(req),
                        "agent 无法解析时必须明确报错，不允许 null agent 流入 SqlExecutor 造成 NPE");
        assertTrue(ex.getMessage().contains("agent"), "报错需可定位：" + ex.getMessage());
        assertTrue(ex.getMessage().contains("87"), "报错需携带 queryId：" + ex.getMessage());
    }

    /** agentId 反查到了但 agent 已被删除/不存在：同样明确报错（历史同因 NPE 口径） */
    @Test
    void deletedAgentFailsWithClearBusinessError() {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setId(1);
        when(chatManageService.getParseInfo(87L, 1)).thenReturn(parseInfo);
        ChatQueryDO storedQuery = new ChatQueryDO();
        storedQuery.setQuestionId(87L);
        storedQuery.setAgentId(6);
        when(chatManageService.getChatQueryDO(87L)).thenReturn(storedQuery);
        when(agentService.getAgent(6)).thenReturn(null);

        ChatExecuteReq req = correctReexecWithoutAgentId();

        IllegalStateException ex =
                assertThrows(IllegalStateException.class, () -> service.buildExecuteContext(req));
        assertTrue(ex.getMessage().contains("agent"), "报错需可定位：" + ex.getMessage());
    }
}
