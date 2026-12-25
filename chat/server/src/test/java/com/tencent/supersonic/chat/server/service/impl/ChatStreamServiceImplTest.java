package com.tencent.supersonic.chat.server.service.impl;

import com.agui.community.core.event.CustomEvent;
import com.agui.community.core.event.Event;
import com.agui.community.core.event.RunErrorEvent;
import com.agui.community.core.event.RunStartedEvent;
import com.agui.community.core.event.StateDeltaEvent;
import com.agui.community.core.event.StateSnapshotEvent;
import com.agui.community.core.event.ToolCallResultEvent;
import com.agui.community.core.event.ToolCallStartEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.chat.server.service.ChatQueryService;
import com.tencent.supersonic.chat.server.stream.ChatStreamReq;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.pojo.enums.QueryType;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SchemaElementType;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.SqlInfo;
import com.tencent.supersonic.headless.api.pojo.request.QueryFilters;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AG-UI 全链路流式编排单测：事件顺序、STATE 载荷字段、服务端执行不信任前端 SQL、 失败路径 RUN_ERROR、runId 幂等。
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

    private List<Event> run(ChatStreamReq req) {
        List<Event> events = new ArrayList<>();
        service.run(req, user, events::add);
        return events;
    }

    private static String type(Event event) {
        return event.type().name();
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
        SchemaElementMatch metricMatch = new SchemaElementMatch();
        SchemaElement metric = new SchemaElement();
        metric.setName("访问量");
        metric.setType(SchemaElementType.METRIC);
        metricMatch.setElement(metric);
        SchemaElementMatch dimensionMatch = new SchemaElementMatch();
        SchemaElement dimension = new SchemaElement();
        dimension.setName("部门");
        dimension.setType(SchemaElementType.DIMENSION);
        dimensionMatch.setElement(dimension);
        top.setElementMatches(new ArrayList<>(List.of(metricMatch, dimensionMatch)));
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

        List<Event> events = run(ChatStreamReq.builder().runId("run-1").queryText("各部门访问量")
                .chatId(3).agentId(1).build());

        List<String> types = new ArrayList<>();
        for (Event event : events) {
            types.add(type(event));
        }
        // 事件顺序契约：RUN_STARTED → 5 个解析阶段 TOOL_CALL_* → STATE_SNAPSHOT →
        // sql_execute TOOL_CALL_* → TOOL_CALL_RESULT → STATE_DELTA → a2ui → RUN_FINISHED
        assertEquals("RUN_STARTED", types.get(0));
        RunStartedEvent started = (RunStartedEvent) events.get(0);
        assertEquals("run-1", started.runId());
        assertEquals("3", started.threadId());
        assertEquals("RUN_FINISHED", types.get(types.size() - 1));

        List<String> toolNames = new ArrayList<>();
        for (Event event : events) {
            if (event instanceof ToolCallStartEvent toolStart) {
                toolNames.add(toolStart.toolCallName());
            }
        }
        assertEquals(Arrays.asList("schema_mapping", "intent_parse", "sql_generate", "sql_correct",
                "sql_translate", "sql_execute"), toolNames);

        // STATE_SNAPSHOT 载荷：候选列表 parseId/S2SQL/数据集/置信度
        StateSnapshotEvent snapshot = events.stream().filter(e -> e instanceof StateSnapshotEvent)
                .map(e -> (StateSnapshotEvent) e).findFirst().orElseThrow();
        List<Map<String, Object>> candidates =
                (List<Map<String, Object>>) ((Map<String, Object>) snapshot.snapshot())
                        .get("candidates");
        assertEquals(2, candidates.size());
        assertEquals(1, candidates.get(0).get("parseId"));
        assertTrue(((String) candidates.get(0).get("s2sql")).contains("SUM(pv)"));
        assertEquals("访问量数据集", candidates.get(0).get("dataSet"));
        assertEquals(0.9, candidates.get(0).get("confidence"));

        // TOOL_CALL_RESULT：queryId、行数、列结构（AG-UI content 为 JSON 字符串）
        ToolCallResultEvent toolResult =
                events.stream().filter(e -> e instanceof ToolCallResultEvent)
                        .map(e -> (ToolCallResultEvent) e).findFirst().orElseThrow();
        Map<String, Object> resultContent =
                new ObjectMapper().readValue(toolResult.content(), Map.class);
        assertEquals(100, ((Number) resultContent.get("queryId")).intValue());
        assertEquals(2, resultContent.get("rowCount"));
        List<Map<String, Object>> columns =
                (List<Map<String, Object>>) resultContent.get("columns");
        assertEquals("部门", columns.get(0).get("name"));

        // STATE_DELTA：最终 SQL、queryId、执行状态
        StateDeltaEvent delta = events.stream().filter(e -> e instanceof StateDeltaEvent)
                .map(e -> (StateDeltaEvent) e).findFirst().orElseThrow();
        Map<String, Object> patchMap = new LinkedHashMap<>();
        for (com.agui.community.core.event.JsonPatchOperation op : delta.delta()) {
            patchMap.put(op.path(), op.value());
        }
        assertEquals("SELECT department, SUM(pv) FROM t_7 GROUP BY department",
                patchMap.get("/finalSql"));
        assertEquals(100L, patchMap.get("/queryId"));
        assertEquals("SUCCESS", patchMap.get("/executeState"));

        // a2ui：A2UI v1.0 官方消息 createSurface → updateDataModel → updateComponents
        List<CustomEvent> a2uiEvents = new ArrayList<>();
        for (Event event : events) {
            if (event instanceof CustomEvent custom && "a2ui".equals(custom.name())) {
                a2uiEvents.add(custom);
            }
        }
        assertEquals(3, a2uiEvents.size());

        // createSurface：声明扩展目录 supersonic:chat
        Map<String, Object> createSurface =
                (Map<String, Object>) ((Map<String, Object>) a2uiEvents.get(0).value())
                        .get("createSurface");
        assertEquals("chat_100", createSurface.get("surfaceId"));
        assertEquals("supersonic:chat", createSurface.get("catalogId"));

        // updateDataModel：数据与列结构在 dataModel（rows/columns/chartType）
        Map<String, Object> updateDataModel =
                (Map<String, Object>) ((Map<String, Object>) a2uiEvents.get(1).value())
                        .get("updateDataModel");
        Map<String, Object> dataModel = (Map<String, Object>) updateDataModel.get("value");
        assertEquals(100L, dataModel.get("queryId"));
        assertEquals("bar", dataModel.get("chartType"));
        assertTrue(((List<?>) dataModel.get("rows")).size() > 0);
        assertTrue(((List<?>) dataModel.get("candidates")).size() > 0);

        // updateComponents：扁平组件表，root 必填；chart+table 用标准 Tabs 表达「图表 / 数据」
        Map<String, Object> updateComponents =
                (Map<String, Object>) ((Map<String, Object>) a2uiEvents.get(2).value())
                        .get("updateComponents");
        List<Map<String, Object>> components =
                (List<Map<String, Object>>) updateComponents.get("components");
        Map<String, Object> rootComponent = null;
        Map<String, Object> tabsComponent = null;
        for (Map<String, Object> component : components) {
            if ("root".equals(component.get("id"))) {
                rootComponent = component;
            }
            if ("Tabs".equals(component.get("component"))) {
                tabsComponent = component;
            }
        }
        assertEquals("Column", rootComponent.get("component"));
        assertNotNull(tabsComponent);
        List<Map<String, Object>> tabs = (List<Map<String, Object>>) tabsComponent.get("tabs");
        assertEquals(6, tabs.size());
        assertEquals("图表", tabs.get(0).get("title"));
        assertEquals("数据", tabs.get(1).get("title"));
        assertEquals("召回信息", tabs.get(2).get("title"));
        assertEquals("LLM解析S2SQL", tabs.get(3).get("title"));
        assertEquals("修正S2SQL", tabs.get(4).get("title"));
        assertEquals("最终执行SQL", tabs.get(5).get("title"));
        // 修正 S2SQL 可编辑（可编辑 + 重新执行入口）；各 SQL Tab 通过 dataModel 绑定
        Map<String, Object> correctedSqlView = components.stream()
                .filter(c -> "corrected_sql_100".equals(c.get("id"))).findFirst().orElseThrow();
        assertEquals(Boolean.TRUE, correctedSqlView.get("editable"));
        assertEquals(Map.of("@path", "/parseInfo/correctedS2SQL"), correctedSqlView.get("sql"));
        // parseInfo 节点：召回指标/维度 + 各阶段 SQL
        Map<String, Object> parseInfo = (Map<String, Object>) dataModel.get("parseInfo");
        assertEquals(List.of("访问量"), parseInfo.get("metrics"));
        assertEquals(List.of("部门"), parseInfo.get("dimensions"));
        assertEquals("SELECT department, SUM(pv) FROM t GROUP BY department",
                parseInfo.get("parsedS2SQL"));
        assertEquals("SELECT department, SUM(pv) FROM t_7 GROUP BY department",
                parseInfo.get("finalSql"));
        // chart/table 组件数据来自 dataModel 绑定而非内联拷贝
        Map<String, Object> chartComponent = components.stream()
                .filter(c -> "Chart".equals(c.get("component"))).findFirst().orElseThrow();
        assertEquals(Map.of("@path", "/chartType"), chartComponent.get("chartType"));
        assertEquals(Map.of("@path", "/rows"), chartComponent.get("rows"));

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

        List<Event> events = run(ChatStreamReq.builder().runId("run-2").queryText("随便问问").build());

        assertEquals(2, events.size());
        assertEquals("RUN_STARTED", type(events.get(0)));
        assertEquals("RUN_ERROR", type(events.get(1)));
        assertEquals("No semantic entities can be mapped against user question.",
                ((RunErrorEvent) events.get(1)).message());
        verify(chatQueryService, never()).execute(any());
    }

    @Test
    void executeFailureEmitsRunError() throws Exception {
        when(chatQueryService.parse(any())).thenReturn(completedParseResp());
        when(chatQueryService.execute(any())).thenThrow(new RuntimeException("db down"));

        List<Event> events =
                run(ChatStreamReq.builder().runId("run-3").queryText("各部门访问量").build());

        RunErrorEvent last = (RunErrorEvent) events.get(events.size() - 1);
        assertEquals("RUN_ERROR", last.type().name());
        assertTrue(last.message().contains("db down"));
    }

    @Test
    void candidateSwitchRunNeverParsesAndTrustsStoredParseOnly() throws Exception {
        SemanticParseInfo stored = completedParseResp().getSelectedParses().get(0);
        when(chatManageService.getParseInfo(100L, 2)).thenReturn(stored);
        when(chatQueryService.execute(any())).thenReturn(executedQueryResult());

        List<Event> events =
                run(ChatStreamReq.builder().runId("run-4").queryId(100L).parseId(2).build());

        // 切换候选 run 不触发解析：入参只有 queryId+parseId
        verify(chatQueryService, never()).parse(any());
        assertEquals("RUN_STARTED", type(events.get(0)));
        List<String> toolNames = new ArrayList<>();
        for (Event event : events) {
            if (event instanceof ToolCallStartEvent toolStart) {
                toolNames.add(toolStart.toolCallName());
            }
        }
        assertEquals(Arrays.asList("sql_execute"), toolNames);
        assertEquals("RUN_FINISHED", type(events.get(events.size() - 1)));
    }

    @Test
    void runIdAcquireIsIdempotentWithinRetention() {
        assertTrue(service.tryAcquireRunId("dup-check"));
        // 在途/保留期内重用同 runId 直接拒绝
        assertFalse(service.tryAcquireRunId("dup-check"));
    }

    @Test
    void duplicateRunIdRejectedWithRunError() {
        List<Event> events = new ArrayList<>();
        service.sendDuplicateError("run-dup", events::add);
        assertEquals(1, events.size());
        RunErrorEvent error = (RunErrorEvent) events.get(0);
        assertEquals("RUN_ERROR", error.type().name());
        assertEquals("duplicate_run_id", error.code());
    }

    @Test
    void streamRequestCarriesOnlyQueryTextAndContext() throws Exception {
        when(chatQueryService.parse(any())).thenReturn(completedParseResp());
        when(chatQueryService.execute(any())).thenReturn(executedQueryResult());

        QueryFilters filters = new QueryFilters();
        run(ChatStreamReq.builder().runId("run-5").queryText("各部门访问量").chatId(3).agentId(1)
                .dataSetId(7L).queryFilters(filters).build());

        // ChatStreamReq 没有 SQL 字段：前端只发问句与上下文，SQL 永远不经过前端
        assertFalse(java.util.Arrays.stream(ChatStreamReq.class.getDeclaredFields())
                .anyMatch(f -> f.getName().toLowerCase().contains("sql")));
    }

    /** 历史重建：由持久化 QueryResult + 候选确定性重建同一 surface 的 A2UI 消息 */
    @Test
    void rebuildA2uiMessagesShouldReuseSameSurfaceAndComponentIds() {
        QueryResult queryResult = executedQueryResult();
        SemanticParseInfo top = new SemanticParseInfo();
        top.setId(1);
        top.setQueryMode("METRIC_AGGREGATE");
        SqlInfo sqlInfo = new SqlInfo();
        sqlInfo.setParsedS2SQL("SELECT department, SUM(pv) FROM t GROUP BY department");
        sqlInfo.setCorrectedS2SQL("SELECT department, SUM(pv) FROM t GROUP BY department");
        top.setSqlInfo(sqlInfo);

        List<Map<String, Object>> messages =
                service.rebuildA2uiMessages(queryResult, new ArrayList<>(List.of(top)));

        assertEquals(3, messages.size());
        Map<String, Object> createSurface =
                (Map<String, Object>) messages.get(0).get("createSurface");
        assertEquals("chat_100", createSurface.get("surfaceId"));
        assertEquals("supersonic:chat", createSurface.get("catalogId"));
        Map<String, Object> updateDataModel =
                (Map<String, Object>) messages.get(1).get("updateDataModel");
        assertEquals("chat_100", updateDataModel.get("surfaceId"));
        Map<String, Object> dataModel = (Map<String, Object>) updateDataModel.get("value");
        assertEquals(2, ((List<?>) dataModel.get("rows")).size());
        assertEquals("SELECT department, SUM(pv) FROM t GROUP BY department",
                ((Map<String, Object>) dataModel.get("parseInfo")).get("parsedS2SQL"));
        Map<String, Object> updateComponents =
                (Map<String, Object>) messages.get(2).get("updateComponents");
        assertEquals("chat_100", updateComponents.get("surfaceId"));
        assertNotNull(((List<?>) updateComponents.get("components")));
    }

    /** 流式解析请求必须带 autoExecute=true：解析候选落库后再执行（内网 Oracle 执行 NPE 根因） */
    @Test
    void streamParseShouldMarkAutoExecute() throws Exception {
        when(chatQueryService.parse(any())).thenReturn(completedParseResp());
        when(chatQueryService.execute(any())).thenReturn(executedQueryResult());

        run(ChatStreamReq.builder().runId("run-auto").queryText("各部门访问量").chatId(3).agentId(1)
                .build());

        ArgumentCaptor<ChatParseReq> captor = ArgumentCaptor.forClass(ChatParseReq.class);
        org.mockito.Mockito.verify(chatQueryService).parse(captor.capture());
        assertTrue(captor.getValue().isAutoExecute(),
                "stream parse must set autoExecute so candidates persist before execute");
    }

    /** 执行失败：RUN_ERROR 之外同步落 FAILED 终态 + 真实原因（历史刷新后显示真实原因） */
    @Test
    void executeFailureShouldPersistFailedStateWithRealReason() throws Exception {
        when(chatQueryService.parse(any())).thenReturn(completedParseResp());
        when(chatQueryService.execute(any())).thenThrow(new RuntimeException(
                "Cannot invoke ... because ExecuteContext.getParseInfo() is null"));

        List<Event> events = run(ChatStreamReq.builder().runId("run-fail").queryText("各部门访问量")
                .chatId(3).agentId(1).build());

        assertTrue(events.stream().anyMatch(e -> e instanceof RunErrorEvent));
        ArgumentCaptor<ChatParseResp> captor = ArgumentCaptor.forClass(ChatParseResp.class);
        verify(chatManageService).updateParseResult(captor.capture());
        assertEquals(ParseResp.ParseState.FAILED, captor.getValue().getState());
        assertTrue(captor.getValue().getErrorMsg().contains("服务端执行失败"));
    }

    @Test
    void singleMetricWithCategoryDimensionKeepsTableNotMetricCard() {
        // #71：单指标+下钻维度（部门 varchar + 访问量 bigint，仅 1 行）不能折叠成纯数字指标卡，
        // 维度列必须走图表/数据 Tabs 表格形态进 DOM
        QueryResult result = executedQueryResult();
        result.setQueryResults(new ArrayList<>(List.of(
                new LinkedHashMap<>(Map.of("department", "A", "pv", 10)))));

        List<Event> events = service.buildA2uiMessages(result,
                completedParseResp().getSelectedParses(), "run-71a");

        List<Map<String, Object>> components = lastComponents(events);
        assertFalse(components.stream().anyMatch(c -> "MetricCard".equals(c.get("component"))),
                "带下钻维度的单指标结果不应渲染 MetricCard：" + components);
        assertTrue(components.stream().anyMatch(c -> "Tabs".equals(c.get("component"))));
        assertTrue(components.stream().anyMatch(c -> "table_100".equals(c.get("id"))));
        assertTrue(components.stream().anyMatch(c -> "chart_100".equals(c.get("id"))));
    }

    @Test
    void singleMetricWithoutDimensionStillRendersMetricCard() {
        // 纯单指标（仅一列数值、无维度、1 行）仍渲染指标卡
        QueryResult result = new QueryResult();
        result.setQueryId(100L);
        result.setQueryState(QueryState.SUCCESS);
        result.setQuerySql("SELECT SUM(pv) FROM t_7");
        result.setQueryColumns(new ArrayList<>(List.of(new QueryColumn("访问量", "bigint", "pv"))));
        result.setQueryResults(new ArrayList<>(List.of(
                new LinkedHashMap<>(Map.of("pv", 30)))));

        List<Event> events = service.buildA2uiMessages(result,
                completedParseResp().getSelectedParses(), "run-71b");

        List<Map<String, Object>> components = lastComponents(events);
        assertTrue(components.stream().anyMatch(c -> "MetricCard".equals(c.get("component"))),
                "无维度单指标应渲染指标卡：" + components);
        assertFalse(components.stream().anyMatch(c -> "Tabs".equals(c.get("component"))));
    }

    /** a2ui 三段消息里的组件表（第三段 updateComponents.components） */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> lastComponents(List<Event> events) {
        CustomEvent updateComponents = events.stream()
                .filter(e -> e instanceof CustomEvent custom && "a2ui".equals(custom.name()))
                .map(e -> (CustomEvent) e)
                .reduce((first, second) -> second).orElseThrow();
        Map<String, Object> payload = (Map<String, Object>)
                ((Map<String, Object>) updateComponents.value()).get("updateComponents");
        return (List<Map<String, Object>>) payload.get("components");
    }
}
