package com.tencent.supersonic.chat.server.service.impl;

import com.tencent.supersonic.chat.api.pojo.response.QueryResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatNodeDO;
import com.tencent.supersonic.chat.server.service.ChatSessionTreeService;
import com.tencent.supersonic.chat.server.service.ChatStreamService;
import com.tencent.supersonic.common.util.JsonUtil;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 双写对账与重建来源开关单测（issue #75）：树读优先、旧会话无树节点回退旧表确定性重建（PR #73 机制）、 开关关闭走旧路径；旧表写入路径不受树影响（batch
 * 保存逻辑未被本改动触碰）。
 */
class ChatManageSessionTreeRebuildTest {

    private ChatManageServiceImpl service;
    private ChatSessionTreeService treeService;
    private ChatStreamService chatStreamService;

    @BeforeEach
    void setUp() throws Exception {
        service = new ChatManageServiceImpl();
        treeService = mock(ChatSessionTreeService.class);
        chatStreamService = mock(ChatStreamService.class);
        setField(service, "chatSessionTreeService", treeService);
        setField(service, "chatStreamService", chatStreamService);
        setField(service, "sessionTreeEnabled", true);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private QueryResp resp() {
        QueryResp resp = new QueryResp();
        resp.setQuestionId(100L);
        resp.setChatId(1L);
        resp.setParseState(ParseResp.ParseState.COMPLETED.name());
        QueryResult queryResult = new QueryResult();
        queryResult.setQueryId(100L);
        queryResult.setQuerySql("SELECT 1");
        resp.setQueryResult(queryResult);
        return resp;
    }

    private void fillA2ui(QueryResp resp) throws Exception {
        Method method = ChatManageServiceImpl.class.getDeclaredMethod("fillA2uiMessages",
                QueryResp.class, List.class);
        method.setAccessible(true);
        List<SemanticParseInfo> parseInfos = new ArrayList<>();
        parseInfos.add(new SemanticParseInfo());
        method.invoke(service, resp, parseInfos);
    }

    private static ChatNodeDO a2uiNode() {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("version", "1.0");
        envelope.put("updateDataModel", Map.of("surfaceId", "chat_100"));
        ChatNodeDO node = new ChatNodeDO();
        node.setId("node-a2ui");
        node.setChatId(1L);
        node.setSeq(5L);
        node.setType("custom");
        node.setPayload(JsonUtil.toString(Map.of("customType", "a2ui", "op", "update_data_model",
                "surfaceId", "chat_100", "body", envelope)));
        return node;
    }

    @Test
    void treeEnabledAndTreeHasSegment_replaysFromTree() throws Exception {
        when(treeService.hasTree(1L)).thenReturn(true);
        when(treeService.findLatestRunSegment(1L, 100L)).thenReturn(List.of(a2uiNode()));

        QueryResp resp = resp();
        fillA2ui(resp);

        assertNotNull(resp.getA2uiMessages());
        assertEquals(1, resp.getA2uiMessages().size());
        assertEquals("1.0", resp.getA2uiMessages().get(0).get("version"));
        verify(chatStreamService, never()).rebuildA2uiMessages(any(), anyList());
    }

    @Test
    void treeEnabledButNoTreeNodes_fallsBackToLegacyRebuild() throws Exception {
        when(treeService.hasTree(1L)).thenReturn(false);
        when(chatStreamService.rebuildA2uiMessages(any(), anyList()))
                .thenReturn(List.of(Map.of("version", "1.0")));

        QueryResp resp = resp();
        fillA2ui(resp);

        assertNotNull(resp.getA2uiMessages());
        verify(chatStreamService).rebuildA2uiMessages(any(), anyList());
        verify(treeService, never()).findLatestRunSegment(any(), any());
    }

    @Test
    void treeDisabled_goesStraightToLegacyRebuild() throws Exception {
        setField(service, "sessionTreeEnabled", false);
        when(chatStreamService.rebuildA2uiMessages(any(), anyList()))
                .thenReturn(List.of(Map.of("version", "1.0")));

        QueryResp resp = resp();
        fillA2ui(resp);

        assertNotNull(resp.getA2uiMessages());
        Mockito.verifyNoInteractions(treeService);
    }
}
