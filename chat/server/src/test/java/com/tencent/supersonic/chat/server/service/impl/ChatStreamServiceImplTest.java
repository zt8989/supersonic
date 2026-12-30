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
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatQueryDO;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.chat.server.service.ChatQueryService;
import com.tencent.supersonic.chat.server.service.ChatSessionTreeService;
import com.tencent.supersonic.chat.server.stream.ChatStreamReq;
import com.tencent.supersonic.chat.server.stream.SessionTreeRecorder;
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
import com.tencent.supersonic.headless.chat.parser.llm.LlmStreamEventPublisher;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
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
    private SessionTreeRecorder sessionTreeRecorder;
    private ChatSessionTreeService chatSessionTreeService;
    private ChatStreamServiceImpl service;
    private User user;

    @BeforeEach
    void setUp() {
        chatQueryService = mock(ChatQueryService.class);
        chatManageService = mock(ChatManageService.class);
        sessionTreeRecorder = mock(SessionTreeRecorder.class);
        chatSessionTreeService = mock(ChatSessionTreeService.class);
        service = new ChatStreamServiceImpl();
        setField(service, "chatQueryService", chatQueryService);
        setField(service, "chatManageService", chatManageService);
        setField(service, "sessionTreeRecorder", sessionTreeRecorder);
        setField(service, "chatSessionTreeService", chatSessionTreeService);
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


    private static Map<String, Object> a2uiPayload(List<CustomEvent> events, int index) {
        for (Object value : ((Map<String, Object>) events.get(index).value()).values()) {
            if (value instanceof Map) {
                return (Map<String, Object>) value;
            }
        }
        throw new AssertionError("a2ui payload missing at index " + index);
    }

    private static List<CustomEvent> a2uiEvents(List<Event> events) {
        List<CustomEvent> result = new ArrayList<>();
        for (Event event : events) {
            if (event instanceof CustomEvent custom && "a2ui".equals(custom.name())) {
                result.add(custom);
            }
        }
        return result;
    }

    private static Map<String, Object> findComponent(List<Map<String, Object>> components,
            String id) {
        return components.stream().filter(c -> id.equals(c.get("id"))).findFirst().orElse(null);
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
        // 事件顺序契约：RUN_STARTED → schema_mapping/intent_parse → a2ui 意图解析节点 →
        // sql_generate/sql_correct/sql_translate → a2ui SQL 节点 → STATE_SNAPSHOT →
        // sql_execute → a2ui 数据查询节点骨架 → TOOL_CALL_RESULT → a2ui 数据 → STATE_DELTA → 终态组件表 →
        // RUN_FINISHED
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

        // a2ui：A2UI v1.0 官方消息分期下发（surface 建立后逐节点 updateDataModel/updateComponents）
        List<CustomEvent> a2uiEvents = a2uiEvents(events);
        assertEquals(11, a2uiEvents.size());

        // 第一批：createSurface → 意图解析节点组件表
        Map<String, Object> createSurface = a2uiPayload(a2uiEvents, 0);
        assertEquals("chat_100", createSurface.get("surfaceId"));
        assertEquals("supersonic:chat", createSurface.get("catalogId"));

        List<Map<String, Object>> intentComponents =
                (List<Map<String, Object>>) a2uiPayload(a2uiEvents, 2).get("components");
        Map<String, Object> intentNode = findComponent(intentComponents, "intent_node_100");
        assertNotNull(intentNode);
        assertEquals("WorkflowNode", intentNode.get("component"));
        assertEquals("意图解析", intentNode.get("title"));
        // 意图解析节点先于 SQL 节点出现（逐节点出现）
        assertTrue(intentComponents.stream().noneMatch(c -> "sql_node_100".equals(c.get("id"))));

        // 第二批组件表：SQL 生成节点出现，默认折叠，五个 SQL Tab + Schema映射/Few-shot 扩展组件
        List<Map<String, Object>> sqlComponents =
                (List<Map<String, Object>>) a2uiPayload(a2uiEvents, 4).get("components");
        Map<String, Object> sqlNode = findComponent(sqlComponents, "sql_node_100");
        assertNotNull(sqlNode);
        assertEquals(Boolean.TRUE, sqlNode.get("collapsible"));
        assertEquals(Boolean.TRUE, sqlNode.get("defaultCollapsed"));
        List<Map<String, Object>> sqlActions = (List<Map<String, Object>>) sqlNode.get("actions");
        // 卡片头部只保留「导出日志」：「LLM解析S2SQL」入口与下方同名 Tab 重复，已删除
        assertEquals(1, sqlActions.size());
        assertEquals("导出日志", sqlActions.get(0).get("label"));
        Map<String, Object> sqlTabs = findComponent(sqlComponents, "sql_tabs_100");
        assertNotNull(sqlTabs);
        List<String> sqlTabTitles = ((List<Map<String, Object>>) sqlTabs.get("tabs")).stream()
                .map(t -> (String) t.get("title")).collect(java.util.stream.Collectors.toList());
        assertEquals(List.of("Schema映射", "Few-shot示例", "LLM解析S2SQL", "修正S2SQL", "最终执行SQL"),
                sqlTabTitles);

        // 第三批组件表：数据查询节点骨架出现（此时还没有 chart/table/MetricCard 数据）
        List<Map<String, Object>> resultSkeleton =
                (List<Map<String, Object>>) a2uiPayload(a2uiEvents, 6).get("components");
        Map<String, Object> resultNode = findComponent(resultSkeleton, "result_node_100");
        assertNotNull(resultNode);
        assertEquals("数据查询", resultNode.get("title"));

        // 终态组件表：标准 Tabs 不再承载六合一信息分组（改由三节点布局表达），
        // 修正 S2SQL 可编辑，组件 id 稳定
        List<Map<String, Object>> components =
                (List<Map<String, Object>>) a2uiPayload(a2uiEvents, 10).get("components");
        Map<String, Object> rootComponent = findComponent(components, "root");
        assertNotNull(rootComponent);
        assertEquals("Column", rootComponent.get("component"));
        // 终态组件表：无思考内容（规则路径无 thought）不下发思考节点（item 37），组件 id 稳定
        assertEquals(List.of("intent_node_100", "sql_node_100", "result_node_100", "selector_100"),
                rootComponent.get("children"));
        // 数据查询节点终态带耗时
        Map<String, Object> resultNodeFinal = findComponent(components, "result_node_100");
        assertNotNull(resultNodeFinal.get("costMs"));

        // 最终 updateDataModel：数据与列结构在 dataModel（rows/columns/chartType/parseInfo）
        Map<String, Object> dataModel =
                (Map<String, Object>) a2uiPayload(a2uiEvents, 9).get("value");
        assertEquals(100L, dataModel.get("queryId"));
        assertEquals("bar", dataModel.get("chartType"));
        assertTrue(((List<?>) dataModel.get("rows")).size() > 0);
        assertTrue(((List<?>) dataModel.get("candidates")).size() > 0);
        assertNotNull(dataModel.get("queryCostMs"));

        // 终态组件表：数据全部经 @path 绑定（ResultView 图表/表格 Switch 二选一）
        Map<String, Object> resultView = findComponent(components, "result_view_100");
        assertEquals("ResultView", resultView.get("component"));
        assertEquals(Map.of("@path", "/chartType"), resultView.get("chartType"));
        assertEquals(Map.of("@path", "/rows"), resultView.get("rows"));
        // 修正 S2SQL 只读展示（对齐上游：无编辑/执行 SQL 入口，不下发 editable）
        Map<String, Object> correctedSqlView = findComponent(components, "corrected_sql_100");
        assertFalse(correctedSqlView.containsKey("editable"));
        assertEquals(Map.of("@path", "/parseInfo/correctedS2SQL"), correctedSqlView.get("sql"));
        // parseInfo 节点：召回指标/维度 + 各阶段 SQL
        Map<String, Object> parseInfo = (Map<String, Object>) dataModel.get("parseInfo");
        assertEquals(List.of("访问量"), parseInfo.get("metrics"));
        assertEquals(List.of("部门"), parseInfo.get("dimensions"));
        assertEquals("SELECT department, SUM(pv) FROM t GROUP BY department",
                parseInfo.get("parsedS2SQL"));
        assertEquals("SELECT department, SUM(pv) FROM t_7 GROUP BY department",
                parseInfo.get("finalSql"));
        // Schema映射行：数据集 + 指标/维度（含来源）
        List<Map<String, Object>> schemaMap =
                (List<Map<String, Object>>) parseInfo.get("schemaMap");
        assertEquals("数据集", schemaMap.get(0).get("type"));
        assertTrue(schemaMap.size() >= 3);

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
    void singleValueResultEmitsMetricCardOnly() throws Exception {
        when(chatQueryService.parse(any())).thenReturn(completedParseResp());
        // 1 行 × 1 指标、无维度列：单值结果
        QueryResult single = new QueryResult();
        single.setQueryId(100L);
        single.setQueryState(QueryState.SUCCESS);
        single.setQuerySql("SELECT SUM(pv) FROM t");
        // 1 行 × 1 列数值、无维度列（如 COUNT 总数）
        single.setQueryColumns(new ArrayList<>(List.of(new QueryColumn("访问量", "bigint", "pv"))));
        single.setQueryResults(List.of(new LinkedHashMap<>(Map.of("pv", 1000))));
        when(chatQueryService.execute(any())).thenReturn(single);

        List<Event> events = run(ChatStreamReq.builder().runId("run-single").queryText("访问量是多少")
                .chatId(3).agentId(1).build());

        List<Map<String, Object>> finalComponents =
                (List<Map<String, Object>>) a2uiPayload(a2uiEvents(events),
                        a2uiEvents(events).size() - 1).get("components");
        // 不下发 ResultView/Chart/Table 组件，只渲染指标卡
        assertTrue(finalComponents.stream().noneMatch(c -> "ResultView".equals(c.get("component"))
                || "Chart".equals(c.get("component")) || "Table".equals(c.get("component"))));
        Map<String, Object> metric = findComponent(finalComponents, "metric_100");
        assertNotNull(metric);
        assertEquals("MetricCard", metric.get("component"));
        Map<String, Object> resultNode = findComponent(finalComponents, "result_node_100");
        assertEquals("metric_100", resultNode.get("child"));
    }

    @Test
    void parseFailedEmitsRunErrorWithoutExecute() throws Exception {
        ChatParseResp failed = new ChatParseResp(100L);
        failed.setState(ParseResp.ParseState.FAILED);
        failed.setErrorMsg("No semantic entities can be mapped against user question.");
        when(chatQueryService.parse(any())).thenReturn(failed);

        List<Event> events = run(ChatStreamReq.builder().runId("run-2").queryText("随便问问").build());

        // RUN_STARTED + 意图解析错误态 a2ui（createSurface/updateDataModel/updateComponents）+ RUN_ERROR
        assertEquals(5, events.size());
        assertEquals("RUN_STARTED", type(events.get(0)));
        assertEquals("RUN_ERROR", type(events.get(4)));
        assertEquals("No semantic entities can be mapped against user question.",
                ((RunErrorEvent) events.get(4)).message());
        // 意图解析节点带解析失败原因
        List<Map<String, Object>> errorComponents =
                (List<Map<String, Object>>) a2uiPayload(a2uiEvents(events), 2).get("components");
        Map<String, Object> intentNode = findComponent(errorComponents, "intent_node_100");
        assertNotNull(intentNode);
        assertEquals(Map.of("@path", "/parseError"), intentNode.get("errorText"));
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

    /**
     * item 55：correct（修正 S2SQL）重执行请求缺 agentId（e2e session-tree③ 现场）： 服务端从已落库
     * query（s2_chat_query.agent_id）反查补齐，执行链路与会话树拿到同一 agent， 不再以 null agentId 走到
     * ExecuteContext.getAgent() == null NPE； editedStatement 仅作会话树 correct_sql ui-action 记录，不进入执行链路
     */
    @Test
    void correctReexecWithoutAgentIdBackfillsFromStoredQuery() throws Exception {
        SemanticParseInfo stored = completedParseResp().getSelectedParses().get(0);
        when(chatManageService.getParseInfo(100L, 2)).thenReturn(stored);
        ChatQueryDO storedQuery = new ChatQueryDO();
        storedQuery.setQuestionId(100L);
        storedQuery.setAgentId(6);
        when(chatManageService.getChatQueryDO(100L)).thenReturn(storedQuery);
        when(chatQueryService.execute(any())).thenReturn(executedQueryResult());

        String editedStatement =
                "SELECT 探测金额, 公司名称 FROM 数据集 GROUP BY 公司名称 ORDER BY 探测金额 DESC LIMIT 10";
        List<Event> events = run(ChatStreamReq.builder().runId("run-correct").chatId(3)
                .queryId(100L).parseId(2).editedStatement(editedStatement).build());

        // 会话树收到补齐后的 agentId + editedStatement（correct_sql ui-action 落库依据）
        ArgumentCaptor<Integer> runStartAgentId = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<String> runStartEditedStatement = ArgumentCaptor.forClass(String.class);
        verify(sessionTreeRecorder).onRunStart(eq(3L), runStartAgentId.capture(), eq("run-correct"),
                eq(100L), eq(2), isNull(), runStartEditedStatement.capture(), isNull(), eq(user));
        assertEquals(6, runStartAgentId.getValue());
        assertEquals(editedStatement, runStartEditedStatement.getValue());

        // 服务端执行拿到补齐后的 agentId（SqlExecutor 记忆回写 ExecuteContext.getAgent() 不再为 null）
        ArgumentCaptor<ChatExecuteReq> captor = ArgumentCaptor.forClass(ChatExecuteReq.class);
        verify(chatQueryService).execute(captor.capture());
        assertEquals(6, captor.getValue().getAgentId());

        // 不触发解析（执行已落库解析），run 正常结束
        verify(chatQueryService, never()).parse(any());
        assertEquals("RUN_FINISHED", type(events.get(events.size() - 1)));
    }

    /**
     * item 58：超长 editedStatement 服务端截断并带 server-truncated 标记后仍透传 onRunStart—— correct_sql ui-action
     * 节点照常落库（不因超长 payload 写库失败被 onRunStart catch 静默吞掉）， run 本身不受影响正常结束
     */
    @Test
    void overlongEditedStatementTruncatedButUiActionStillRecorded() throws Exception {
        SemanticParseInfo stored = completedParseResp().getSelectedParses().get(0);
        when(chatManageService.getParseInfo(100L, 2)).thenReturn(stored);
        when(chatQueryService.execute(any())).thenReturn(executedQueryResult());

        String overlong = "SELECT 探测金额 FROM 数据 -- "
                + "a".repeat(ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH + 500);
        List<Event> events = run(ChatStreamReq.builder().runId("run-overlong").chatId(3)
                .queryId(100L).parseId(2).editedStatement(overlong).build());

        // 会话树收到截断后的文本：保留前缀 + 截断标记（含原始长度与上限）
        ArgumentCaptor<String> editedCaptor = ArgumentCaptor.forClass(String.class);
        verify(sessionTreeRecorder).onRunStart(eq(3L), any(), eq("run-overlong"), eq(100L), eq(2),
                isNull(), editedCaptor.capture(), isNull(), eq(user));
        String recorded = editedCaptor.getValue();
        assertTrue(recorded.length() < overlong.length());
        assertTrue(recorded.length() <= ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH,
                "截断产物必须满足硬上限 ≤ " + ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH);
        assertTrue(recorded.startsWith("SELECT 探测金额 FROM 数据 -- "));
        assertTrue(recorded.contains("[server-truncated]"));
        assertTrue(recorded.contains("原始长度 " + overlong.length() + " 字符"));
        assertTrue(recorded.contains("上限 " + ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH));
        // ui-action 节点照常记录、run 正常结束（节点不丢）
        assertEquals("RUN_FINISHED", type(events.get(events.size() - 1)));
        assertTrue(events.stream().noneMatch(e -> "RUN_ERROR".equals(e.type().name())));
    }

    /**
     * item 58（review MEDIUM-1/MINOR-2）：截断契约——null 安全；等于/小于上限原样返回； 输出硬上限 ≤ 上限且幂等（二次应用不变、marker
     * 原始长度准确）；覆盖 8001-9999 与 10000+ 原文
     */
    @Test
    void editedStatementLimitBoundaryContract() {
        org.junit.jupiter.api.Assertions.assertNull(ChatStreamReq.limitEditedStatement(null));
        String boundary = "x".repeat(ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH);
        assertEquals(boundary, ChatStreamReq.limitEditedStatement(boundary));
        String under = "SELECT 1";
        assertEquals(under, ChatStreamReq.limitEditedStatement(under));
        assertFalse(ChatStreamReq.limitEditedStatement(under).contains("server-truncated"),
                "不超限的文本不得被改动");

        // 覆盖 8001-9999 与 10000+ 原文：硬上限、原始长度准确、幂等
        for (int originalLength : new int[] {8001, 8_500, 9_000, 9_999, 10_000, 20_000}) {
            String original = "y".repeat(originalLength);
            String once = ChatStreamReq.limitEditedStatement(original);
            assertTrue(once.length() <= ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH,
                    "原文 " + originalLength + " 截断产物超硬上限：" + once.length());
            assertTrue(once.contains("原始长度 " + originalLength + " 字符"),
                    "原文 " + originalLength + " 的 marker 原始长度必须准确");
            String twice = ChatStreamReq.limitEditedStatement(once);
            assertEquals(once, twice, "原文 " + originalLength + " 二次应用必须幂等不变");
        }
    }

    /**
     * item 58（review MINOR-1）：截断边界落在代理对中间时不拆散增补字符（emoji）： 两种奇偶布局保证必有一次命中 Character.isHighSurrogate
     * 回退分支，产物无孤立代理且满足硬上限与幂等
     */
    @Test
    void truncationAtSurrogateBoundaryNeverSplitsPair() {
        // 全 emoji（9000 字符，代理对落在偶数位）与前置 1 个 ASCII（对齐奇移一位）：两种奇偶覆盖 cut 落点
        String evenPairs = "\uD83D\uDE00".repeat(4500);
        String oddShifted = "a" + evenPairs;
        for (String original : new String[] {evenPairs, oddShifted}) {
            String limited = ChatStreamReq.limitEditedStatement(original);
            assertTrue(limited.length() <= ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH);
            assertTrue(limited.contains("原始长度 " + original.length() + " 字符"));
            assertNoLoneSurrogate(limited);
            assertEquals(limited, ChatStreamReq.limitEditedStatement(limited), "必须幂等");
        }
    }

    /** 产物中不得出现孤立高代理（代理对被截断拆散） */
    private static void assertNoLoneSurrogate(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isHighSurrogate(text.charAt(i))) {
                assertTrue(i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1)),
                        "位置 " + i + " 代理对被拆散");
            }
        }
    }

    /**
     * item 55：反查不到 agentId（query 无记录/无 agent_id）时尽力而为不阻断流， 由执行侧 buildExecuteContext 兑现明确业务错误（见
     * ChatQueryServiceImplExecuteContextTest）
     */
    @Test
    void correctReexecBackfillIsBestEffortWhenQueryRecordMissing() throws Exception {
        SemanticParseInfo stored = completedParseResp().getSelectedParses().get(0);
        when(chatManageService.getParseInfo(100L, 2)).thenReturn(stored);
        when(chatManageService.getChatQueryDO(100L)).thenReturn(null);
        when(chatQueryService.execute(any()))
                .thenThrow(new IllegalStateException("执行失败：agent 无法解析"));

        List<Event> events = run(ChatStreamReq.builder().runId("run-correct-no-agent").chatId(3)
                .queryId(100L).parseId(2).editedStatement("SELECT 1").build());

        // 反查无果不抛出阻断流：落 RUN_ERROR 终态 + 真实原因（执行侧明确报错）
        RunErrorEvent last = (RunErrorEvent) events.get(events.size() - 1);
        assertEquals("RUN_ERROR", last.type().name());
        assertTrue(last.message().contains("agent 无法解析"));
    }

    @Test
    void streamPropagatesE2eScenarioIntoExecutorThreadAndCleansUp() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> seenInExecutor =
                new java.util.concurrent.atomic.AtomicReference<>();
        // 断言点在 STREAM_EXECUTOR 工作线程上：X-E2E-Scenario 从 HTTP 线程传播到位
        when(chatQueryService.parse(any())).thenAnswer(inv -> {
            seenInExecutor.set(com.tencent.supersonic.common.e2e.E2eScenarioContext.get());
            return completedParseResp();
        });
        when(chatQueryService.execute(any())).thenReturn(executedQueryResult());

        com.tencent.supersonic.common.e2e.E2eScenarioContext.set("ut-scenario");
        try {
            org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter =
                    service.stream(ChatStreamReq.builder().runId("run-e2e-scenario")
                            .queryText("各部门访问量").chatId(3).agentId(1).build(), user);
            long deadline = System.currentTimeMillis() + 10_000;
            while (seenInExecutor.get() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            emitter.complete();
            org.junit.jupiter.api.Assertions.assertEquals("ut-scenario", seenInExecutor.get(),
                    "X-E2E-Scenario 必须透传到流式工作线程（LLM replay 场景匹配依据）");
            // 清理发生在工作线程任务 finally（E2eScenarioContext.clear），主线程上下文由本测试自行兜底
            org.junit.jupiter.api.Assertions.assertEquals("ut-scenario",
                    com.tencent.supersonic.common.e2e.E2eScenarioContext.get(),
                    "HTTP 线程上下文在请求生命周期内保持，由过滤器 finally 清理");
        } finally {
            com.tencent.supersonic.common.e2e.E2eScenarioContext.clear();
        }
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
    void requeryRunAppliesServerSideOverrideWithoutRestFallback() throws Exception {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setId(2);
        parseInfo.setQueryMode("METRIC_AGGREGATE");
        SqlInfo sqlInfo = new SqlInfo();
        sqlInfo.setParsedS2SQL("SELECT department, SUM(pv) FROM t GROUP BY department");
        sqlInfo.setCorrectedS2SQL("SELECT department, SUM(pv) FROM t GROUP BY department");
        parseInfo.setSqlInfo(sqlInfo);
        when(chatManageService.getParseInfo(100L, 2)).thenReturn(parseInfo);
        when(chatQueryService.queryData(any(), any())).thenReturn(executedQueryResult());

        List<Event> events = run(ChatStreamReq.builder().runId("run-requery").queryId(100L)
                .parseId(2).chatId(3).agentId(1)
                .dateInfo(new com.tencent.supersonic.common.pojo.DateConf()).build());

        // 重新查询 run：服务端覆盖日期后重查（queryData），不走 execute / parse 同步链路
        verify(chatQueryService).queryData(any(), any());
        verify(chatQueryService, never()).execute(any());
        verify(chatQueryService, never()).parse(any());
        assertEquals("RUN_FINISHED", events.get(events.size() - 1).type().name());
        assertTrue(events.stream().noneMatch(event -> "RUN_ERROR".equals(event.type().name())));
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

    /** 历史重建：同一 surfaceId / 组件 id，三节点 workflow 布局 */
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

        assertEquals(11, messages.size());
        Map<String, Object> createSurface =
                (Map<String, Object>) messages.get(0).get("createSurface");
        assertEquals("chat_100", createSurface.get("surfaceId"));
        assertEquals("supersonic:chat", createSurface.get("catalogId"));
        Map<String, Object> updateDataModel =
                (Map<String, Object>) messages.get(1).get("updateDataModel");
        assertEquals("chat_100", updateDataModel.get("surfaceId"));
        Map<String, Object> dataModel = (Map<String, Object>) updateDataModel.get("value");
        assertEquals("SELECT department, SUM(pv) FROM t GROUP BY department",
                ((Map<String, Object>) dataModel.get("parseInfo")).get("parsedS2SQL"));
        // rows 在执行数据到位后的 updateDataModel（第 8 段，index 7）出现
        Map<String, Object> dataModelWithRows =
                (Map<String, Object>) messages.get(7).get("updateDataModel");
        assertEquals(2,
                ((List<?>) ((Map<String, Object>) dataModelWithRows.get("value")).get("rows"))
                        .size());
        Map<String, Object> updateComponents =
                (Map<String, Object>) messages.get(2).get("updateComponents");
        assertEquals("chat_100", updateComponents.get("surfaceId"));
        assertNotNull(((List<?>) updateComponents.get("components")));
        // 终态组件表与直播 run 同构：三节点 + ResultView
        List<Map<String, Object>> finalComponents =
                (List<Map<String, Object>>) ((Map<String, Object>) messages.get(10)
                        .get("updateComponents")).get("components");
        assertNotNull(finalComponents.stream().filter(c -> "result_node_100".equals(c.get("id")))
                .findFirst().orElse(null));
        assertTrue(finalComponents.stream().anyMatch(c -> "ResultView".equals(c.get("component"))));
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

    /** item 37：解析期间大模型增量按 TOOL_CALL_ARGS delta 流式透传，终态并入 dataModel.thinking */
    @Test
    void thinkingStreamsAsToolCallArgsDeltasAndLandsInDataModel() throws Exception {
        when(chatManageService.createChatQuery(any())).thenReturn(100L);
        when(chatQueryService.parse(any())).thenAnswer(invocation -> {
            LlmStreamEventPublisher.fireMessageStart(100L);
            LlmStreamEventPublisher.fireMessageDelta(100L, "逐步推理：");
            LlmStreamEventPublisher.fireMessageDelta(100L, "先召回了访问量指标");
            LlmStreamEventPublisher.fireMessageEnd(100L);
            return completedParseResp();
        });
        when(chatQueryService.execute(any())).thenReturn(executedQueryResult());

        List<Event> events = run(ChatStreamReq.builder().runId("run-think").queryText("各部门访问量")
                .chatId(3).agentId(1).build());

        // thinking TOOL_CALL 先于阶段 TOOL_CALL（解析开始前开启）
        List<String> toolNames = new ArrayList<>();
        for (Event event : events) {
            if (event instanceof ToolCallStartEvent toolStart) {
                toolNames.add(toolStart.toolCallName());
            }
        }
        assertEquals("thinking", toolNames.get(0));

        // 增量正文原文逐块透传（非整包 JSON），可被前端逐字渲染
        List<String> deltas = new ArrayList<>();
        String thinkingCallId = null;
        for (Event event : events) {
            if (event instanceof ToolCallStartEvent toolStart
                    && "thinking".equals(toolStart.toolCallName())) {
                thinkingCallId = toolStart.toolCallId();
            }
            if (event instanceof com.agui.community.core.event.ToolCallArgsEvent args
                    && args.toolCallId().equals(thinkingCallId)) {
                deltas.add(args.delta());
            }
        }
        assertEquals(2, deltas.size());
        assertEquals("逐步推理：", deltas.get(0));
        assertEquals("先召回了访问量指标", deltas.get(1));

        // 终态：thinking 保留在 dataModel（刷新后一致），文本为增量累积
        List<CustomEvent> a2ui = a2uiEvents(events);
        Map<String, Object> lastDataModel = null;
        for (CustomEvent event : a2ui) {
            Object updateDataModel = ((Map<String, Object>) event.value()).get("updateDataModel");
            if (updateDataModel instanceof Map) {
                lastDataModel =
                        (Map<String, Object>) ((Map<String, Object>) updateDataModel).get("value");
            }
        }
        Map<String, Object> thinking = (Map<String, Object>) lastDataModel.get("thinking");
        assertNotNull(thinking, "终态 dataModel 应保留 thinking");
        assertEquals("done", thinking.get("status"));
        assertEquals("逐步推理：先召回了访问量指标", thinking.get("text"));
    }

    /** item 37：规则路径无思考内容时终态不下发思考节点（不再出现「已完成（0 字）」空思考卡） */
    @Test
    void rulePathWithoutThoughtDropsThinkingNodeInFinalComponents() throws Exception {
        when(chatManageService.createChatQuery(any())).thenReturn(100L);
        when(chatQueryService.parse(any())).thenReturn(completedParseResp());
        when(chatQueryService.execute(any())).thenReturn(executedQueryResult());

        List<Event> events = run(ChatStreamReq.builder().runId("run-rule").queryText("各部门访问量")
                .chatId(3).agentId(1).build());

        List<CustomEvent> a2ui = a2uiEvents(events);
        assertFalse(a2ui.isEmpty());
        // 终态批次：最后一条 updateComponents 不含 thinking_node，最后一份 dataModel 无 thinking 键
        Map<String, Object> lastDataModel = null;
        List<Map<String, Object>> lastComponents = null;
        for (CustomEvent event : a2ui) {
            Map<String, Object> payload = (Map<String, Object>) event.value();
            if (payload.get("updateDataModel") instanceof Map) {
                lastDataModel =
                        (Map<String, Object>) ((Map<String, Object>) payload.get("updateDataModel"))
                                .get("value");
            }
            if (payload.get("updateComponents") instanceof Map) {
                lastComponents = (List<Map<String, Object>>) ((Map<String, Object>) payload
                        .get("updateComponents")).get("components");
            }
        }
        assertFalse(lastDataModel.containsKey("thinking"), "无思考内容不应留下 thinking 键");
        assertTrue(lastComponents.stream().noneMatch(c -> "thinking_node_100".equals(c.get("id"))),
                "无思考内容终态不应下发思考节点");
        // 数据查询节点不受影响
        assertNotNull(lastComponents.stream().filter(c -> "result_node_100".equals(c.get("id")))
                .findFirst().orElse(null));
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

    /**
     * 底层 SQL 执行失败（JdbcExecutor 吞掉异常放进 errorMsg 正常返回，如 ORA-00907）：
     * 数据查询节点必须渲染失败态与真实原因，不能按成功空结果渲染导致前端永远"数据查询中"
     */
    @Test
    void swallowedSqlFailureEmitsResultErrorInsteadOfEmptySuccess() throws Exception {
        when(chatQueryService.parse(any())).thenReturn(completedParseResp());
        QueryResult failed = new QueryResult();
        failed.setQueryId(100L);
        // 上游 SqlExecutor 历史 bug 口径：errorMsg 才是真实失败信号，queryState 可能仍被标成 SUCCESS
        failed.setQueryState(QueryState.SUCCESS);
        failed.setQuerySql("WITH t_5 AS (SELECT * FROM db_a.model_a) t2 SELECT * FROM t_5");
        failed.setQueryColumns(new ArrayList<>());
        failed.setQueryResults(new ArrayList<>());
        failed.setErrorMsg("ORA-00907: missing right parenthesis");
        when(chatQueryService.execute(any())).thenReturn(failed);

        List<Event> events = run(ChatStreamReq.builder().runId("run-ora").queryText("各部门访问量")
                .chatId(3).agentId(1).build());

        // RUN_ERROR 终态带数据库真实错误（ORA 原文透传）
        RunErrorEvent last = (RunErrorEvent) events.get(events.size() - 1);
        assertEquals("RUN_ERROR", last.type().name());
        assertTrue(last.message().contains("ORA-00907"));
        // 数据查询节点渲染失败态：result_node / result_view 带 errorText 绑定
        List<CustomEvent> a2ui = a2uiEvents(events);
        List<Map<String, Object>> errorComponents =
                (List<Map<String, Object>>) a2uiPayload(a2ui, a2ui.size() - 1).get("components");
        Map<String, Object> resultNode = findComponent(errorComponents, "result_node_100");
        assertEquals(Map.of("@path", "/resultError"), resultNode.get("errorText"));
        Map<String, Object> resultView = findComponent(errorComponents, "result_view_100");
        assertEquals(Map.of("@path", "/resultError"), resultView.get("errorText"));
        // 修正 S2SQL 无编辑/执行入口（不下发 editable）
        Map<String, Object> correctedSql = findComponent(errorComponents, "corrected_sql_100");
        assertFalse(correctedSql.containsKey("editable"));
        // 不下发成功终态：无 TOOL_CALL_RESULT、无耗时刷新
        assertTrue(events.stream().noneMatch(e -> e instanceof ToolCallResultEvent));
        assertTrue(resultNode.get("costMs") == null);
        // FAILED 终态落库带真实原因
        ArgumentCaptor<ChatParseResp> captor = ArgumentCaptor.forClass(ChatParseResp.class);
        verify(chatManageService).updateParseResult(captor.capture());
        assertEquals(ParseResp.ParseState.FAILED, captor.getValue().getState());
        assertTrue(captor.getValue().getErrorMsg().contains("ORA-00907"));
    }

    /** 重新查询遇到底层 SQL 失败：同样渲染失败态 + RUN_ERROR，不按成功空结果渲染 */
    @Test
    void requerySqlFailureEmitsResultError() throws Exception {
        SemanticParseInfo parseInfo = new SemanticParseInfo();
        parseInfo.setId(2);
        parseInfo.setQueryMode("METRIC_AGGREGATE");
        SqlInfo sqlInfo = new SqlInfo();
        sqlInfo.setCorrectedS2SQL("SELECT department, SUM(pv) FROM t GROUP BY department");
        parseInfo.setSqlInfo(sqlInfo);
        when(chatManageService.getParseInfo(100L, 2)).thenReturn(parseInfo);
        QueryResult failed = new QueryResult();
        failed.setQueryId(100L);
        failed.setQueryState(QueryState.SUCCESS);
        failed.setQueryResults(new ArrayList<>());
        failed.setQueryColumns(new ArrayList<>());
        failed.setErrorMsg("ORA-00907: missing right parenthesis");
        when(chatQueryService.queryData(any(), any())).thenReturn(failed);

        List<Event> events = run(ChatStreamReq.builder().runId("run-requery-ora").queryId(100L)
                .parseId(2).chatId(3).agentId(1)
                .dateInfo(new com.tencent.supersonic.common.pojo.DateConf()).build());

        RunErrorEvent last = (RunErrorEvent) events.get(events.size() - 1);
        assertEquals("RUN_ERROR", last.type().name());
        assertTrue(last.message().contains("ORA-00907"));
        List<CustomEvent> a2ui = a2uiEvents(events);
        List<Map<String, Object>> errorComponents =
                (List<Map<String, Object>>) a2uiPayload(a2ui, a2ui.size() - 1).get("components");
        Map<String, Object> resultNode = findComponent(errorComponents, "result_node_100");
        assertEquals(Map.of("@path", "/resultError"), resultNode.get("errorText"));
    }

    /** 底层查询失败判定：有数据行视为部分成功；无行 + errorMsg/非 SUCCESS 视为失败 */
    @Test
    void queryFailureDetectionContract() {
        assertTrue(ChatStreamServiceImpl.isQueryFailed(null));
        // 有数据行：即使带 errorMsg（如翻译告警）也按数据展示
        QueryResult withRows = executedQueryResult();
        withRows.setErrorMsg("warn");
        assertFalse(ChatStreamServiceImpl.isQueryFailed(withRows));
        // 无行 + SUCCESS + 无 errorMsg：空结果不是失败
        QueryResult emptySuccess = new QueryResult();
        emptySuccess.setQueryState(QueryState.SUCCESS);
        emptySuccess.setQueryResults(new ArrayList<>());
        assertFalse(ChatStreamServiceImpl.isQueryFailed(emptySuccess));
        // 无行 + SUCCESS + errorMsg（ORA 案例）：失败
        QueryResult oraLike = new QueryResult();
        oraLike.setQueryState(QueryState.SUCCESS);
        oraLike.setQueryResults(new ArrayList<>());
        oraLike.setErrorMsg("ORA-00907: missing right parenthesis");
        assertTrue(ChatStreamServiceImpl.isQueryFailed(oraLike));
        assertEquals("SQL 执行失败：ORA-00907: missing right parenthesis",
                ChatStreamServiceImpl.describeQueryFailure(oraLike));
        // 无行 + 非 SUCCESS：失败
        QueryResult invalid = new QueryResult();
        invalid.setQueryState(QueryState.INVALID);
        assertTrue(ChatStreamServiceImpl.isQueryFailed(invalid));
        assertTrue(ChatStreamServiceImpl.describeQueryFailure(invalid).contains("INVALID"));
    }

    /** #71：单指标+下钻维度（仅 1 行）不能折叠成指标卡，维度值必须走 ResultView 表格/图表形态进 DOM */
    @Test
    void singleMetricWithCategoryDimensionKeepsResultViewNotMetricCard() {
        QueryResult result = executedQueryResult();
        result.setQueryResults(
                new ArrayList<>(List.of(new LinkedHashMap<>(Map.of("department", "A", "pv", 10)))));

        List<Map<String, Object>> components = lastRebuildComponents(result);

        assertFalse(components.stream().anyMatch(c -> "MetricCard".equals(c.get("component"))),
                "带下钻维度的单指标结果不应渲染 MetricCard：" + components);
        assertTrue(components.stream().anyMatch(c -> "ResultView".equals(c.get("component"))));
        assertTrue(components.stream().anyMatch(c -> "WorkflowNode".equals(c.get("component"))));
    }

    /** 纯单指标（仅一列数值、无维度、1 行）只渲染指标卡（无 ResultView/图表/表格） */
    @Test
    void singleMetricWithoutDimensionStillRendersMetricCard() {
        QueryResult result = new QueryResult();
        result.setQueryId(100L);
        result.setQueryState(QueryState.SUCCESS);
        result.setQuerySql("SELECT SUM(pv) FROM t_7");
        result.setQueryColumns(new ArrayList<>(List.of(new QueryColumn("访问量", "bigint", "pv"))));
        result.setQueryResults(new ArrayList<>(List.of(new LinkedHashMap<>(Map.of("pv", 30)))));

        List<Map<String, Object>> components = lastRebuildComponents(result);

        assertTrue(components.stream().anyMatch(c -> "MetricCard".equals(c.get("component"))),
                "无维度单指标应渲染指标卡：" + components);
        assertFalse(components.stream().anyMatch(c -> "ResultView".equals(c.get("component"))));
    }

    /** 历史重建消息里的组件表（最后一段 updateComponents.components） */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> lastRebuildComponents(QueryResult result) {
        List<Map<String, Object>> messages = service.rebuildA2uiMessages(result,
                new ArrayList<>(completedParseResp().getSelectedParses()));
        Map<String, Object> payload =
                (Map<String, Object>) messages.get(messages.size() - 1).get("updateComponents");
        return (List<Map<String, Object>>) payload.get("components");
    }
}
