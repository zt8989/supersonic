package com.tencent.supersonic.chat.server.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.chat.server.service.ChatQueryService;
import com.tencent.supersonic.chat.server.stream.AgUiEvent;
import com.tencent.supersonic.chat.server.stream.ChatStreamReq;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.QueryType;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SqlInfo;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilters;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.lang.reflect.Field;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AG-UI 全链路流式编排单测：事件顺序、STATE 载荷字段、服务端执行不信任前端 SQL、
 * 失败路径 RUN_ERROR、runId 幂等。
 */
class ChatStreamServiceImplTest {

    private ChatQueryService chatQueryService;
    private ChatManageService chatManageService;
    private ChatStreamServiceImpl service;
    private User user;

    @BeforeEach
    void setUp() {
        chatQueryService = mock(ChatQueryService.class);
        chatManageService = mock(ChatManageService.class);
        service = new ChatStreamServiceImpl();
        setField(service, "chatQueryService", chatQueryService);
        setField(service, "chatManageService", chatManageService);
        setField(service, "objectMapper", new ObjectMapper());
        user = new User();
        user.setName("admin");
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

    private List<AgUiEvent> run(ChatStreamReq req) {
        List<AgUiEvent> events = new ArrayList<>();
        service.run(req, user, events::add);
        return events;
    }

    private ChatParseResp completedParseResp() {
        ChatParseResp resp = new ChatParseResp(100L);
        resp.setState(ParseResp.ParseState.COMPLETED);

        SemanticParseInfo top = new SemanticParseInfo();
        top.setId(1);
        top.setQueryMode("METRIC_AGGREGATE");
        top.setQueryType(QueryType.AGGREGATE);
        top.setScore(0.9);
        SchemaElement dataSet = new SchemaElement();
        dataSet.setId(7L);
        dataSet.setName("访问量数据集");
        top.setDataSet(dataSet);
        SqlInfo sqlInfo = new SqlInfo();
        sqlInfo.setParsedS2SQL("SELECT department, SUM(pv) FROM t GROUP BY department");
        sqlInfo.setCorrectedS2SQL("SELECT department, SUM(pv) FROM t GROUP BY department");
        sqlInfo.setQuerySQL("SELECT department, SUM(pv) FROM t_7 GROUP BY department");
        top.setSqlInfo(sqlInfo);
        resp.getSelectedParses().add(top);

        SemanticParseInfo second = new SemanticParseInfo();
        second.setId(2);
        second.setScore(0.5);
        second.setDataSet(dataSet);
        resp.getSelectedParses().add(second);
        return resp;
    }

    private QueryResult executedQueryResult() {
        QueryResult result = new QueryResult();
        result.setQueryId(100L);
        result.setQueryState(QueryState.SUCCESS);
        result.setQuerySql("SELECT department, SUM(pv) FROM t_7 GROUP BY department");
        List<QueryColumn> columns = new ArrayList<>();
        columns.add(new QueryColumn("部门", "varchar", "department"));
        columns.add(new QueryColumn("访问量", "bigint", "pv"));
        result.setQueryColumns(columns);
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("department", "A");
        row.put("pv", 10);
        rows.add(row);
        row = new LinkedHashMap<>();
        row.put("department", "B");
        row.put("pv", 20);
        rows.add(row);
        result.setQueryResults(rows);
        return result;
    }

    @Test
    void happyPathEventOrderAndPayloads() throws Exception {
        when(chatQueryService.parse(any())).thenReturn(completedParseResp());
        when(chatQueryService.execute(any())).thenReturn(executedQueryResult());

        List<AgUiEvent> events = run(ChatStreamReq.builder().runId("run-1").queryText("各部门访问量")
                .chatId(3).agentId(1).build());

        List<String> types = new ArrayList<>();
        for (AgUiEvent event : events) {
            types.add(event.getType());
        }
        // 事件顺序契约：RUN_STARTED → 5 个解析阶段 TOOL_CALL_* → STATE_SNAPSHOT →
        // sql_execute TOOL_CALL_* → TOOL_CALL_RESULT → STATE_DELTA → a2ui → RUN_FINISHED
        assertEquals("RUN_STARTED", types.get(0));
        assertEquals("run-1", events.get(0).getRunId());
        assertEquals(3L, events.get(0).getThreadId());
        assertEquals("RUN_FINISHED", types.get(types.size() - 1));

        List<String> toolNames = new ArrayList<>();
        for (AgUiEvent event : events) {
            if ("TOOL_CALL_START".equals(event.getType())) {
                toolNames.add(event.getToolCallName());
            }
        }
        assertEquals(Arrays.asList("schema_mapping", "intent_parse", "sql_generate",
                "sql_correct", "sql_translate", "sql_execute"), toolNames);

        // 每个事件都带 runId/timestamp/schemaVersion
        for (AgUiEvent event : events) {
            assertEquals("run-1", event.getRunId());
            assertTrue(event.getTimestamp() != null);
            assertEquals("1.0", event.getSchemaVersion());
        }

        // STATE_SNAPSHOT 载荷：候选列表 parseId/S2SQL/数据集/置信度
        AgUiEvent snapshot = events.stream()
                .filter(e -> "STATE_SNAPSHOT".equals(e.getType())).findFirst().orElseThrow();
        List<Map<String, Object>> candidates =
                (List<Map<String, Object>>) snapshot.getSnapshot().get("candidates");
        assertEquals(2, candidates.size());
        assertEquals(1, candidates.get(0).get("parseId"));
        assertTrue(((String) candidates.get(0).get("s2sql")).contains("SUM(pv)"));
        assertEquals("访问量数据集", candidates.get(0).get("dataSet"));
        assertEquals(0.9, candidates.get(0).get("confidence"));

        // TOOL_CALL_RESULT：queryId、行数、列结构
        AgUiEvent toolResult = events.stream()
                .filter(e -> "TOOL_CALL_RESULT".equals(e.getType())).findFirst().orElseThrow();
        assertEquals(100L, toolResult.getContent().get("queryId"));
        assertEquals(2, toolResult.getContent().get("rowCount"));
        List<Map<String, Object>> columns =
                (List<Map<String, Object>>) toolResult.getContent().get("columns");
        assertEquals("部门", columns.get(0).get("name"));

        // STATE_DELTA：最终 SQL、queryId、执行状态
        AgUiEvent delta = events.stream()
                .filter(e -> "STATE_DELTA".equals(e.getType())).findFirst().orElseThrow();
        Map<String, Object> patchMap = new LinkedHashMap<>();
        for (Map<String, Object> op : delta.getDeltaOps()) {
            patchMap.put((String) op.get("path"), op.get("value"));
        }
        assertEquals("SELECT department, SUM(pv) FROM t_7 GROUP BY department",
                patchMap.get("/finalSql"));
        assertEquals(100L, patchMap.get("/queryId"));
        assertEquals("SUCCESS", patchMap.get("/executeState"));

        // a2ui：chart + table，chart 带 queryId 与推荐图表类型
        List<AgUiEvent> a2uiEvents = new ArrayList<>();
        for (AgUiEvent event : events) {
            if ("CUSTOM".equals(event.getType()) && "a2ui".equals(event.getName())) {
                a2uiEvents.add(event);
            }
        }
        List<String> componentTypes = new ArrayList<>();
        for (AgUiEvent event : a2uiEvents) {
            Map<String, Object> component =
                    (Map<String, Object>) event.getValue().get("component");
            if (component != null) {
                componentTypes.add((String) component.get("type"));
                if ("chart".equals(component.get("type"))) {
                    assertEquals(100L, component.get("queryId"));
                    assertEquals("bar", component.get("chartType"));
                }
            }
        }
        assertTrue(componentTypes.containsAll(Arrays.asList("chart", "table")));
        // 多候选附带 candidate_selector
        assertTrue(componentTypes.contains("candidate_selector"));

        // a2ui 事件位于 RUN_FINISHED 之前
        assertTrue(types.indexOf("CUSTOM") < types.size() - 1);

        // 服务端执行不信任前端 SQL：execute 入参由服务端构建，仅含 queryId/parseId 等上下文
        ArgumentCaptor<ChatExecuteReq> captor = ArgumentCaptor.forClass(ChatExecuteReq.class);
        verify(chatQueryService).execute(captor.capture());
        ChatExecuteReq executeReq = captor.getValue();
        assertEquals(100L, executeReq.getQueryId());
        assertEquals(1, executeReq.getParseId());
        assertEquals("", executeReq.getQueryText());
    }

    @Test
    void parseFailedEmitsRunErrorWithoutExecute() throws Exception {
        ChatParseResp failed = new ChatParseResp(100L);
        failed.setState(ParseResp.ParseState.FAILED);
        failed.setErrorMsg("No semantic entities can be mapped against user question.");
        when(chatQueryService.parse(any())).thenReturn(failed);

        List<AgUiEvent> events = run(ChatStreamReq.builder().runId("run-2")
                .queryText("随便问问").build());

        assertEquals(2, events.size());
        assertEquals("RUN_STARTED", events.get(0).getType());
        assertEquals("RUN_ERROR", events.get(1).getType());
        assertEquals("No semantic entities can be mapped against user question.",
                events.get(1).getMessage());
        verify(chatQueryService, never()).execute(any());
    }

    @Test
    void executeFailureEmitsRunError() throws Exception {
        when(chatQueryService.parse(any())).thenReturn(completedParseResp());
        when(chatQueryService.execute(any())).thenThrow(new RuntimeException("db down"));

        List<AgUiEvent> events = run(ChatStreamReq.builder().runId("run-3")
                .queryText("各部门访问量").build());

        AgUiEvent last = events.get(events.size() - 1);
        assertEquals("RUN_ERROR", last.getType());
        assertTrue(last.getMessage().contains("db down"));
    }

    @Test
    void candidateSwitchRunNeverParsesAndTrustsStoredParseOnly() throws Exception {
        SemanticParseInfo stored = completedParseResp().getSelectedParses().get(0);
        when(chatManageService.getParseInfo(100L, 2)).thenReturn(stored);
        when(chatQueryService.execute(any())).thenReturn(executedQueryResult());

        List<AgUiEvent> events = run(ChatStreamReq.builder().runId("run-4")
                .queryId(100L).parseId(2).build());

        // 切换候选 run 不触发解析：入参只有 queryId+parseId
        verify(chatQueryService, never()).parse(any());
        assertEquals("RUN_STARTED", events.get(0).getType());
        List<String> toolNames = new ArrayList<>();
        for (AgUiEvent event : events) {
            if ("TOOL_CALL_START".equals(event.getType())) {
                toolNames.add(event.getToolCallName());
            }
        }
        assertEquals(Arrays.asList("sql_execute"), toolNames);
        assertEquals("RUN_FINISHED", events.get(events.size() - 1).getType());
    }

    @Test
    void runIdAcquireIsIdempotentWithinRetention() {
        assertTrue(service.tryAcquireRunId("dup-check"));
        // 在途/保留期内重用同 runId 直接拒绝
        assertFalse(service.tryAcquireRunId("dup-check"));
    }

    @Test
    void duplicateRunIdRejectedWithRunError() {
        List<AgUiEvent> events = new ArrayList<>();
        service.sendDuplicateError("run-dup", events::add);
        assertEquals(1, events.size());
        assertEquals("RUN_ERROR", events.get(0).getType());
        assertEquals("duplicate_run_id", events.get(0).getCode());
        assertEquals("run-dup", events.get(0).getRunId());
    }

    @Test
    void streamRequestCarriesOnlyQueryTextAndContext() throws Exception {
        when(chatQueryService.parse(any())).thenReturn(completedParseResp());
        when(chatQueryService.execute(any())).thenReturn(executedQueryResult());

        QueryFilters filters = new QueryFilters();
        run(ChatStreamReq.builder().runId("run-5").queryText("各部门访问量")
                .chatId(3).agentId(1).dataSetId(7L).queryFilters(filters).build());

        // ChatStreamReq 没有 SQL 字段：前端只发问句与上下文，SQL 永远不经过前端
        assertFalse(java.util.Arrays.stream(ChatStreamReq.class.getDeclaredFields()).anyMatch(
                f -> f.getName().toLowerCase().contains("sql")));
    }
}
