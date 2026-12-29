package com.tencent.supersonic.chat.server.service.impl;

import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.server.agent.Agent;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatQueryDO;
import com.tencent.supersonic.chat.server.pojo.ParseContext;
import com.tencent.supersonic.chat.server.service.AgentService;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * item 58：parse 链路 ParseContext.agent 装配单测（口径对齐 item 55 的
 * {@link ChatQueryServiceImplExecuteContextTest}）。
 *
 * <p>
 * 既有缺陷：buildParseContext 缺 agentId 时仍把 null agent 装入 ParseContext—— 解析链路
 * （NL2PluginParser/PlainTextParser.accept、NL2SQLParser、ErrorMsgRewriteProcessor、
 * QueryRecommendProcessor、QueryReqConverter）均直接解引用 parseContext.getAgent()， null agent 必 NPE（search 链路
 * 直接 500，parse 链路以含糊 NullPointerException 落 FAILED）。 修复契约：缺 agentId 从已落库
 * query（s2_chat_query.agent_id）反查补齐并回填请求； 仍无法解析时抛明确业务错误，parse 入口转 FAILED 终态落库。
 * </p>
 */
class ChatQueryServiceImplParseContextTest {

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

    private static ChatParseReq parseReqWithoutAgentId(Long queryId) {
        ChatParseReq req = new ChatParseReq();
        req.setQueryText("各部门访问量");
        req.setChatId(3);
        req.setQueryId(queryId);
        return req;
    }

    /** 补齐路径：请求缺 agentId 时从已落库 query 反查（s2_chat_query.agent_id）装配 agent */
    @Test
    void missingAgentIdIsBackfilledFromStoredQuery() {
        ChatQueryDO storedQuery = new ChatQueryDO();
        storedQuery.setQuestionId(88L);
        storedQuery.setAgentId(6);
        when(chatManageService.getChatQueryDO(88L)).thenReturn(storedQuery);
        Agent agent = new Agent();
        agent.setId(6);
        agent.setName("商务仪");
        when(agentService.getAgent(6)).thenReturn(agent);

        ChatParseReq req = parseReqWithoutAgentId(88L);

        ParseContext context = service.buildParseContext(req, new ChatParseResp(88L));
        assertNotNull(context.getAgent(), "缺 agentId 的 parse 请求必须反查补齐 agent，不允许 null");
        assertEquals(6, context.getAgent().getId());
        // 回填请求体：后续链路（解析器/处理器/日志）可用同一 agentId
        assertEquals(6, req.getAgentId());
    }

    /** 请求已带 agentId 时直查 agent，不触发反查 */
    @Test
    void presentAgentIdIsUsedWithoutBackfill() {
        Agent agent = new Agent();
        agent.setId(9);
        when(agentService.getAgent(9)).thenReturn(agent);

        ChatParseReq req = parseReqWithoutAgentId(88L);
        req.setAgentId(9);

        ParseContext context = service.buildParseContext(req, new ChatParseResp(88L));
        assertEquals(9, context.getAgent().getId());
        verify(chatManageService, never()).getChatQueryDO(any());
    }

    /** 反查无果（query 无记录/无 agent_id）：抛明确业务错误，不允许 null agent 流入解析链路 NPE */
    @Test
    void unresolvableAgentFailsWithClearBusinessErrorInsteadOfNullAgent() {
        when(chatManageService.getChatQueryDO(88L)).thenReturn(null);

        ChatParseReq req = parseReqWithoutAgentId(88L);

        IllegalStateException ex =
                assertThrows(IllegalStateException.class, () -> service.buildParseContext(req,
                        new ChatParseResp(88L)), "agent 无法解析时必须明确报错，不允许 null agent 流入解析链路");
        assertTrue(ex.getMessage().contains("agent"), "报错需可定位：" + ex.getMessage());
        assertTrue(ex.getMessage().contains("88"), "报错需携带 queryId：" + ex.getMessage());
    }

    /** agentId 反查到了但 agent 已被删除/不存在：同样明确报错（历史 NPE 同因口径） */
    @Test
    void deletedAgentFailsWithClearBusinessError() {
        ChatQueryDO storedQuery = new ChatQueryDO();
        storedQuery.setQuestionId(88L);
        storedQuery.setAgentId(6);
        when(chatManageService.getChatQueryDO(88L)).thenReturn(storedQuery);
        when(agentService.getAgent(6)).thenReturn(null);

        ChatParseReq req = parseReqWithoutAgentId(88L);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.buildParseContext(req, new ChatParseResp(88L)));
        assertTrue(ex.getMessage().contains("agent"), "报错需可定位：" + ex.getMessage());
    }

    /**
     * parse 入口集成口径：agent 无法解析时返回 FAILED 终态响应（带可定位原因）并落库， 不向上抛 500、也不以含糊
     * NullPointerException 落 FAILED（issue #53 终态口径）
     */
    @Test
    void parseAbortsAgentUnresolvableWithFailedRespPersisted() {
        ChatParseReq req = parseReqWithoutAgentId(88L);
        when(chatManageService.getChatQueryDO(88L)).thenReturn(null);

        ChatParseResp resp = service.parse(req);

        assertEquals(ParseResp.ParseState.FAILED, resp.getState());
        assertTrue(resp.getErrorMsg().contains("agent 无法解析"),
                "FAILED 原因需可定位：" + resp.getErrorMsg());
        assertTrue(resp.getSelectedParses().isEmpty());
        // FAILED 终态 + 真实原因落 s2_chat_query（历史记录可见，口径同 issue #53）
        verify(chatManageService).updateParseResult(resp);
        // 未走到解析候选落库
        verify(chatManageService, never()).batchAddParse(any(), any());
    }
}
