package com.tencent.supersonic.chat.server.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.chat.server.service.ChatQueryService;
import com.tencent.supersonic.chat.server.service.ChatStreamService;
import com.tencent.supersonic.chat.server.stream.AgUiEvent;
import com.tencent.supersonic.chat.server.stream.AgUiEventSink;
import com.tencent.supersonic.chat.server.stream.AgUiEventType;
import com.tencent.supersonic.chat.server.stream.ChatStreamReq;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AG-UI 全链路流式编排实现：解析（schema_mapping / intent_parse / sql_generate / sql_correct /
 * sql_translate）→ STATE_SNAPSHOT（候选列表）→ 服务端自动执行 top-1（sql_execute）→
 * TOOL_CALL_RESULT → STATE_DELTA → a2ui 渲染消息 → RUN_FINISHED；任何失败落 RUN_ERROR 并带真实原因。
 *
 * <p>
 * keep-alive 注释行每 15s 一次（小于前端 30s 空闲超时），前端对任意字节重置空闲计时。
 * runId 幂等：在途 run 的 runId 不允许重复进入。服务端执行永远基于已落库解析，不信任任何前端 SQL。
 * </p>
 */
@Service("ChatStreamService")
@Slf4j
public class ChatStreamServiceImpl implements ChatStreamService {

    /** keep-alive 注释行间隔（秒）：必须小于前端空闲超时（默认 30s） */
    private static final long KEEP_ALIVE_INTERVAL_SECONDS = 15;

    /** runId 注册表（幂等）：runId → 首次使用时间戳；结束后仍保留一段保留期，窗口内重用直接拒绝 */
    private static final ConcurrentHashMap<String, Long> ACTIVE_RUNS = new ConcurrentHashMap<>();

    /** runId 保留期（毫秒）：run 结束后窗口内重用同 runId 仍拒绝（幂等语义） */
    static final long RUN_ID_RETENTION_MS = 10 * 60 * 1000L;

    private static final ExecutorService STREAM_EXECUTOR = Executors.newFixedThreadPool(16, r -> {
        Thread thread = new Thread(r, "chat-stream");
        thread.setDaemon(true);
        return thread;
    });

    private static final ScheduledExecutorService KEEP_ALIVE_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "chat-stream-keepalive");
                thread.setDaemon(true);
                return thread;
            });

    @Autowired
    private ChatQueryService chatQueryService;

    @Autowired
    private ChatManageService chatManageService;

    @Autowired
    private ObjectMapper objectMapper;

    @Override
    public SseEmitter stream(ChatStreamReq req, User user) {
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean closed = new AtomicBoolean(false);

        String runId = StringUtils.isNotBlank(req.getRunId()) ? req.getRunId()
                : UUID.randomUUID().toString();
        req.setRunId(runId);

        // runId 幂等：在途或保留期内的 runId 不开新 run，直接回 RUN_ERROR
        if (!tryAcquireRunId(runId)) {
            sendDuplicateError(runId, event -> sendEvent(emitter, closed, event));
            completeQuietly(emitter);
            return emitter;
        }

        keepAlive(emitter, closed);
        Runnable cleanup = () -> closed.set(true);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(t -> cleanup.run());

        STREAM_EXECUTOR.submit(() -> {
            try {
                run(req, user, event -> sendEvent(emitter, closed, event));
            } finally {
                completeQuietly(emitter);
            }
        });
        return emitter;
    }

    /** 清理超过保留期的 runId，避免注册表无限增长 */
    private static void sweepStaleRunIds() {
        long now = System.currentTimeMillis();
        ACTIVE_RUNS.entrySet().removeIf(entry -> now - entry.getValue() > RUN_ID_RETENTION_MS);
    }

    /** 尝试占用 runId：成功返回 true；已在途或保留期内返回 false（包可见便于单测） */
    static boolean tryAcquireRunId(String runId) {
        sweepStaleRunIds();
        return ACTIVE_RUNS.putIfAbsent(runId, System.currentTimeMillis()) == null;
    }

    /** runId 幂等：重复 runId 直接落 RUN_ERROR（包可见便于单测断言） */
    void sendDuplicateError(String runId, AgUiEventSink sink) {
        AgUiEvent dup = AgUiEvent.of(AgUiEventType.RUN_ERROR, runId);
        dup.setCode("duplicate_run_id");
        dup.setMessage(String.format("runId %s 已在执行中，拒绝重复进入", runId));
        sink.send(dup);
    }

    /**
     * 编排主流程（sink 抽象便于单测断言事件顺序）。
     * 事件顺序契约：RUN_STARTED → TOOL_CALL_*（schema_mapping/intent_parse/sql_generate/
     * sql_correct/sql_translate）→ STATE_SNAPSHOT → TOOL_CALL_*(sql_execute) →
     * TOOL_CALL_RESULT → STATE_DELTA → CUSTOM(a2ui)* → RUN_FINISHED；失败路径落 RUN_ERROR。
     */
    void run(ChatStreamReq req, User user, AgUiEventSink sink) {
        String runId = req.getRunId();
        Long chatId = req.getChatId() == null ? 0L : req.getChatId().longValue();
        // RUN_ERROR 是终态：其后不再发 RUN_FINISHED（AG-UI 语义）
        AtomicBoolean errored = new AtomicBoolean(false);
        AgUiEventSink guarded = event -> {
            if (AgUiEventType.RUN_ERROR.name().equals(event.getType())) {
                errored.set(true);
            }
            sink.send(event);
        };
        try {
            AgUiEvent runStarted = AgUiEvent.of(AgUiEventType.RUN_STARTED, runId);
            runStarted.setThreadId(chatId);
            guarded.send(runStarted);

            if (req.getParseId() != null && req.getQueryId() != null
                    && StringUtils.isBlank(req.getQueryText())) {
                // 切换候选 run：入参只带 parseId，服务端取回已落库解析再执行
                runCandidateSwitch(req, user, guarded);
            } else {
                runFullPipeline(req, user, guarded);
            }

            if (!errored.get()) {
                guarded.send(AgUiEvent.of(AgUiEventType.RUN_FINISHED, runId));
            }
        } catch (Exception e) {
            log.error("chat stream run failed, runId:{}, queryText:{}", runId,
                    req.getQueryText(), e);
            AgUiEvent error = AgUiEvent.of(AgUiEventType.RUN_ERROR, runId);
            error.setCode("run_failed");
            error.setMessage(String.valueOf(e.getMessage()));
            sink.send(error);
        }
    }

    /** 完整 run：解析 → 阶段事件 → STATE_SNAPSHOT → 自动执行 top-1 */
    private void runFullPipeline(ChatStreamReq req, User user, AgUiEventSink sink) {
        ChatParseReq parseReq = new ChatParseReq();
        parseReq.setQueryText(req.getQueryText());
        parseReq.setChatId(req.getChatId());
        parseReq.setAgentId(req.getAgentId());
        parseReq.setDataSetId(req.getDataSetId());
        parseReq.setQueryFilters(req.getQueryFilters());
        parseReq.setUser(user);
        parseReq.setDisableLLM(req.isDisableLLM());

        ChatParseResp parseResp = chatQueryService.parse(parseReq);
        if (parseResp.getState() == ParseResp.ParseState.FAILED
                || CollectionUtils.isEmpty(parseResp.getSelectedParses())) {
            AgUiEvent error = AgUiEvent.of(AgUiEventType.RUN_ERROR, req.getRunId());
            error.setCode(resolveErrorCode(parseResp));
            error.setMessage(StringUtils.defaultIfBlank(parseResp.getErrorMsg(),
                    "no candidate parse produced"));
            sink.send(error);
            return;
        }

        emitParseStageEvents(parseResp, req.getRunId(), sink);
        emitStateSnapshot(parseResp, req.getRunId(), sink);
        SemanticParseInfo top1 = parseResp.getSelectedParses().get(0);
        executeAndRender(parseResp.getQueryId(), top1, parseResp.getSelectedParses(), req, user,
                sink);
    }

    /** 切换候选 run：只信任服务端落库的解析 */
    private void runCandidateSwitch(ChatStreamReq req, User user, AgUiEventSink sink) {
        SemanticParseInfo parseInfo = chatManageService.getParseInfo(req.getQueryId(),
                req.getParseId());
        if (parseInfo == null) {
            AgUiEvent error = AgUiEvent.of(AgUiEventType.RUN_ERROR, req.getRunId());
            error.setCode("parse_not_found");
            error.setMessage(String.format("queryId=%s parseId=%s 的解析不存在", req.getQueryId(),
                    req.getParseId()));
            sink.send(error);
            return;
        }
        List<SemanticParseInfo> candidates = new ArrayList<>();
        candidates.add(parseInfo);
        emitStateSnapshot(buildCandidateSnapshot(req.getQueryId(), candidates), req.getRunId(),
                sink);
        executeAndRender(req.getQueryId(), parseInfo, candidates, req, user, sink);
    }

    /** 解析阶段 → TOOL_CALL 事件序列（ARGS 里放候选 S2SQL 片段、纠正/翻译结果等元数据） */
    private void emitParseStageEvents(ChatParseResp parseResp, String runId, AgUiEventSink sink) {
        SemanticParseInfo top1 = parseResp.getSelectedParses().get(0);
        List<Map<String, Object>> stages = new ArrayList<>();

        Map<String, Object> mappingMeta = new LinkedHashMap<>();
        SchemaElement dataSet = top1.getDataSet();
        if (dataSet != null) {
            mappingMeta.put("dataSetId", dataSet.getId());
            mappingMeta.put("dataSetName", dataSet.getName());
        }
        mappingMeta.put("elementMatchCount",
                top1.getElementMatches() == null ? 0 : top1.getElementMatches().size());
        stages.add(stageMeta("schema_mapping", mappingMeta));

        Map<String, Object> intentMeta = new LinkedHashMap<>();
        intentMeta.put("queryMode", top1.getQueryMode());
        intentMeta.put("queryType", top1.getQueryType() == null ? null : top1.getQueryType().name());
        intentMeta.put("score", top1.getScore());
        stages.add(stageMeta("intent_parse", intentMeta));

        if (top1.getSqlInfo() != null
                && StringUtils.isNotBlank(top1.getSqlInfo().getParsedS2SQL())) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("parsedS2SQL", top1.getSqlInfo().getParsedS2SQL());
            stages.add(stageMeta("sql_generate", meta));
        }
        if (top1.getSqlInfo() != null
                && StringUtils.isNotBlank(top1.getSqlInfo().getCorrectedS2SQL())) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("correctedS2SQL", top1.getSqlInfo().getCorrectedS2SQL());
            stages.add(stageMeta("sql_correct", meta));
        }
        if (top1.getSqlInfo() != null && StringUtils.isNotBlank(top1.getSqlInfo().getQuerySQL())) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("translatedSql", top1.getSqlInfo().getQuerySQL());
            stages.add(stageMeta("sql_translate", meta));
        }

        for (Map<String, Object> stage : stages) {
            emitToolCall(sink, runId, (String) stage.get("toolCallName"),
                    (Map<String, Object>) stage.get("metadata"));
        }
    }

    private Map<String, Object> stageMeta(String name, Map<String, Object> metadata) {
        Map<String, Object> stage = new LinkedHashMap<>();
        stage.put("toolCallName", name);
        stage.put("metadata", metadata);
        return stage;
    }

    private void emitToolCall(AgUiEventSink sink, String runId, String toolCallName,
            Map<String, Object> metadata) {
        String toolCallId = toolCallName + "-" + UUID.randomUUID();
        AgUiEvent start = AgUiEvent.of(AgUiEventType.TOOL_CALL_START, runId);
        start.setToolCallId(toolCallId);
        start.setToolCallName(toolCallName);
        sink.send(start);

        AgUiEvent args = AgUiEvent.of(AgUiEventType.TOOL_CALL_ARGS, runId);
        args.setToolCallId(toolCallId);
        args.setDelta(toJson(metadata));
        args.setMetadata(metadata);
        sink.send(args);

        AgUiEvent end = AgUiEvent.of(AgUiEventType.TOOL_CALL_END, runId);
        end.setToolCallId(toolCallId);
        sink.send(end);
    }

    private void emitStateSnapshot(ChatParseResp parseResp, String runId, AgUiEventSink sink) {
        emitStateSnapshot(buildCandidateSnapshot(parseResp.getQueryId(),
                parseResp.getSelectedParses()), runId, sink);
    }

    private Map<String, Object> buildCandidateSnapshot(Long queryId,
            List<SemanticParseInfo> candidates) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("queryId", queryId);
        List<Map<String, Object>> candidateList = new ArrayList<>();
        if (candidates != null) {
            for (SemanticParseInfo info : candidates) {
                Map<String, Object> candidate = new LinkedHashMap<>();
                candidate.put("parseId", info.getId());
                candidate.put("s2sql", info.getSqlInfo() == null ? null
                        : StringUtils.defaultIfBlank(info.getSqlInfo().getParsedS2SQL(),
                                info.getSqlInfo().getCorrectedS2SQL()));
                candidate.put("dataSet", info.getDataSet() == null ? null : info.getDataSet().getName());
                candidate.put("dataSetId", info.getDataSet() == null ? null : info.getDataSet().getId());
                candidate.put("queryMode", info.getQueryMode());
                candidate.put("confidence", info.getScore());
                candidateList.add(candidate);
            }
        }
        snapshot.put("candidates", candidateList);
        return snapshot;
    }

    private void emitStateSnapshot(Map<String, Object> snapshot, String runId,
            AgUiEventSink sink) {
        AgUiEvent event = AgUiEvent.of(AgUiEventType.STATE_SNAPSHOT,
                StringUtils.defaultString(runId));
        event.setSnapshot(snapshot);
        sink.send(event);
    }

    /** 服务端执行 top-1 并转 A2UI 渲染消息（SQL 只在服务端） */
    private void executeAndRender(Long queryId, SemanticParseInfo parseInfo,
            List<SemanticParseInfo> candidates, ChatStreamReq streamReq, User user,
            AgUiEventSink sink) {
        String runId = streamReq.getRunId();
        ChatExecuteReq executeReq = new ChatExecuteReq();
        executeReq.setQueryId(queryId);
        executeReq.setParseId(parseInfo.getId());
        executeReq.setAgentId(streamReq.getAgentId());
        executeReq.setChatId(streamReq.getChatId());
        executeReq.setUser(user);
        executeReq.setSaveAnswer(true);
        executeReq.setQueryText("");

        emitToolCallWithRunId(runId, sink, "sql_execute", Map.of("queryId", queryId,
                "parseId", parseInfo.getId()));

        QueryResult queryResult;
        try {
            queryResult = chatQueryService.execute(executeReq);
        } catch (Exception e) {
            throw new RuntimeException(String.format("服务端执行失败：%s", e.getMessage()), e);
        }
        if (queryResult == null) {
            AgUiEvent error = AgUiEvent.of(AgUiEventType.RUN_ERROR, runId);
            error.setCode("execute_failed");
            error.setMessage("服务端执行 top-1 候选失败：无执行结果");
            sink.send(error);
            return;
        }

        // TOOL_CALL_RESULT：queryId、行数、列结构
        AgUiEvent result = AgUiEvent.of(AgUiEventType.TOOL_CALL_RESULT, runId);
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("queryId", queryResult.getQueryId());
        content.put("rowCount",
                queryResult.getQueryResults() == null ? 0 : queryResult.getQueryResults().size());
        List<Map<String, Object>> columns = new ArrayList<>();
        if (queryResult.getQueryColumns() != null) {
            for (QueryColumn column : queryResult.getQueryColumns()) {
                Map<String, Object> col = new LinkedHashMap<>();
                col.put("name", column.getName());
                col.put("type", column.getType());
                col.put("bizName", column.getBizName());
                columns.add(col);
            }
        }
        content.put("columns", columns);
        result.setContent(content);
        sink.send(result);

        // STATE_DELTA：最终 SQL、queryId、执行状态、默认口径等附加信息
        AgUiEvent delta = AgUiEvent.of(AgUiEventType.STATE_DELTA, runId);
        List<Map<String, Object>> ops = new ArrayList<>();
        ops.add(AgUiEvent.patch("add", "/finalSql", queryResult.getQuerySql()));
        ops.add(AgUiEvent.patch("add", "/queryId", queryResult.getQueryId()));
        ops.add(AgUiEvent.patch("add", "/executeState",
                queryResult.getQueryState() == null ? null : queryResult.getQueryState().name()));
        ops.add(AgUiEvent.patch("add", "/textSummary", queryResult.getTextSummary()));
        delta.setDeltaOps(ops);
        sink.send(delta);

        // a2ui 渲染消息
        for (AgUiEvent a2ui : buildA2uiMessages(queryResult, candidates, runId)) {
            sink.send(a2ui);
        }
    }

    /** QueryResult → 受限 A2UI 组件目录（chart/table/text/markdown/metric_card/candidate_selector） */
    List<AgUiEvent> buildA2uiMessages(QueryResult queryResult,
            List<SemanticParseInfo> candidates, String runId) {
        List<AgUiEvent> events = new ArrayList<>();
        String surfaceId = "chat-" + queryResult.getQueryId();
        events.add(a2uiMessage(runId, surfaceAction("surface.create", surfaceId)));

        Long queryId = queryResult.getQueryId();
        int rowCount = queryResult.getQueryResults() == null ? 0
                : queryResult.getQueryResults().size();

        if (StringUtils.isNotBlank(queryResult.getTextSummary())) {
            Map<String, Object> component = component("markdown", surfaceId);
            component.put("content", queryResult.getTextSummary());
            events.add(a2uiMessage(runId, componentAction(surfaceId, component)));
        } else if (rowCount == 1 && isSingleMetric(queryResult)) {
            Map<String, Object> component = component("metric_card", surfaceId);
            component.put("queryId", queryId);
            component.put("title", metricTitle(queryResult));
            component.put("value", firstValue(queryResult));
            events.add(a2uiMessage(runId, componentAction(surfaceId, component)));
        } else {
            Map<String, Object> chart = component("chart", surfaceId);
            chart.put("queryId", queryId);
            chart.put("chartType", recommendChartType(queryResult));
            chart.put("columns", columnPayload(queryResult));
            chart.put("data", queryResult.getQueryResults());
            events.add(a2uiMessage(runId, componentAction(surfaceId, chart)));

            Map<String, Object> table = component("table", surfaceId);
            table.put("queryId", queryId);
            table.put("columns", columnPayload(queryResult));
            table.put("data", queryResult.getQueryResults());
            events.add(a2uiMessage(runId, componentAction(surfaceId, table)));
        }

        if (candidates != null && candidates.size() > 1) {
            Map<String, Object> selector = component("candidate_selector", surfaceId);
            List<Map<String, Object>> cands = new ArrayList<>();
            for (SemanticParseInfo info : candidates) {
                Map<String, Object> cand = new LinkedHashMap<>();
                cand.put("parseId", info.getId());
                cand.put("s2sql", info.getSqlInfo() == null ? null
                        : info.getSqlInfo().getParsedS2SQL());
                cand.put("dataSet", info.getDataSet() == null ? null : info.getDataSet().getName());
                cands.add(cand);
            }
            selector.put("candidates", cands);
            events.add(a2uiMessage(runId, componentAction(surfaceId, selector)));
        }
        return events;
    }

    private boolean isSingleMetric(QueryResult queryResult) {
        if (queryResult.getQueryColumns() == null
                || queryResult.getQueryColumns().size() != 2) {
            return false;
        }
        String first = queryResult.getQueryColumns().get(1).getType();
        return StringUtils.containsIgnoreCase(first, "number")
                || StringUtils.containsIgnoreCase(first, "int")
                || StringUtils.containsIgnoreCase(first, "decimal")
                || StringUtils.containsIgnoreCase(first, "double")
                || StringUtils.containsIgnoreCase(first, "float");
    }

    private String metricTitle(QueryResult queryResult) {
        return queryResult.getQueryColumns().get(1).getName();
    }

    private Object firstValue(QueryResult queryResult) {
        Map<String, Object> row = queryResult.getQueryResults().get(0);
        String bizName = queryResult.getQueryColumns().get(1).getBizName();
        return row.containsKey(bizName) ? row.get(bizName) : row.values().iterator().next();
    }

    /** 推荐图表类型：单指标聚合 → bar；指标维度均匀 → bar；带时间维度 → line；少类别 → pie */
    private String recommendChartType(QueryResult queryResult) {
        if (queryResult.getQueryColumns() == null) {
            return "table";
        }
        String queryMode = StringUtils.defaultString(queryResult.getQueryMode());
        if (queryResult.getQueryColumns().size() == 2 && rowCount(queryResult) > 1) {
            return "bar";
        }
        if (queryMode.contains("METRIC_GROUP")) {
            return "line";
        }
        if (rowCount(queryResult) > 1 && queryResult.getQueryColumns().size() == 2) {
            return "bar";
        }
        return "table";
    }

    private int rowCount(QueryResult queryResult) {
        return queryResult.getQueryResults() == null ? 0 : queryResult.getQueryResults().size();
    }

    private List<Map<String, Object>> columnPayload(QueryResult queryResult) {
        List<Map<String, Object>> columns = new ArrayList<>();
        if (queryResult.getQueryColumns() != null) {
            for (QueryColumn column : queryResult.getQueryColumns()) {
                Map<String, Object> col = new LinkedHashMap<>();
                col.put("name", column.getName());
                col.put("type", column.getType());
                col.put("bizName", column.getBizName());
                columns.add(col);
            }
        }
        return columns;
    }

    private Map<String, Object> surfaceAction(String action, String surfaceId) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("action", action);
        message.put("surfaceId", surfaceId);
        return message;
    }

    private Map<String, Object> component(String type, String surfaceId) {
        Map<String, Object> component = new LinkedHashMap<>();
        component.put("type", type);
        component.put("id", type + "-" + UUID.randomUUID());
        component.put("surfaceId", surfaceId);
        return component;
    }

    private Map<String, Object> componentAction(String surfaceId, Map<String, Object> component) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("action", "component.create");
        message.put("surfaceId", surfaceId);
        message.put("component", component);
        return message;
    }

    private AgUiEvent a2uiMessage(String runId, Map<String, Object> message) {
        return AgUiEvent.a2ui(runId, message);
    }

    private void emitToolCallWithRunId(String runId, AgUiEventSink sink, String toolCallName,
            Map<String, Object> metadata) {
        String toolCallId = toolCallName + "-" + UUID.randomUUID();
        AgUiEvent start = AgUiEvent.of(AgUiEventType.TOOL_CALL_START, runId);
        start.setToolCallId(toolCallId);
        start.setToolCallName(toolCallName);
        sink.send(start);

        AgUiEvent args = AgUiEvent.of(AgUiEventType.TOOL_CALL_ARGS, runId);
        args.setToolCallId(toolCallId);
        args.setDelta(toJson(metadata));
        args.setMetadata(metadata);
        sink.send(args);

        AgUiEvent end = AgUiEvent.of(AgUiEventType.TOOL_CALL_END, runId);
        end.setToolCallId(toolCallId);
        sink.send(end);
    }

    /** resolveErrorCode：失败时的错误码（errorType 优先） */
    private String resolveErrorCode(ChatParseResp parseResp) {
        if (parseResp.getErrorType() != null) {
            return parseResp.getErrorType().name().toLowerCase();
        }
        return "parse_failed";
    }

    private void keepAlive(SseEmitter emitter, AtomicBoolean closed) {
        ScheduledFuture<?> keepAlive = KEEP_ALIVE_SCHEDULER.scheduleAtFixedRate(() -> {
            try {
                if (!closed.get()) {
                    synchronized (emitter) {
                        emitter.send(SseEmitter.event().comment("keep-alive"));
                    }
                }
            } catch (Exception e) {
                closed.set(true);
            }
        }, KEEP_ALIVE_INTERVAL_SECONDS, KEEP_ALIVE_INTERVAL_SECONDS, TimeUnit.SECONDS);
        emitter.onCompletion(() -> keepAlive.cancel(false));
        emitter.onTimeout(() -> keepAlive.cancel(false));
    }

    private void sendEvent(SseEmitter emitter, AtomicBoolean closed, AgUiEvent event) {
        if (closed.get()) {
            return;
        }
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().name(event.getType())
                        .data(toJson(event), MediaType.APPLICATION_JSON));
            }
        } catch (Exception e) {
            closed.set(true);
        }
    }

    private void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignore) {
            // 客户端已断开等情况
        }
    }

    private String toJson(Object data) {
        try {
            return objectMapper.writeValueAsString(data);
        } catch (Exception e) {
            return "{}";
        }
    }
}
