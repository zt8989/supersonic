package com.tencent.supersonic.chat.server.service.impl;
import com.agui.community.core.event.CustomEvent;
import com.agui.community.core.event.Event;
import com.agui.community.core.event.EventType;
import com.agui.community.core.event.JsonPatchOperation;
import com.agui.community.core.event.RunErrorEvent;
import com.agui.community.core.event.RunFinishedEvent;
import com.agui.community.core.event.RunStartedEvent;
import com.agui.community.core.event.StateDeltaEvent;
import com.agui.community.core.event.StateSnapshotEvent;
import com.agui.community.core.event.ToolCallArgsEvent;
import com.agui.community.core.event.ToolCallEndEvent;
import com.agui.community.core.event.ToolCallResultEvent;
import com.agui.community.core.event.ToolCallStartEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.supersonic.chat.api.pojo.request.ChatExecuteReq;
import com.tencent.supersonic.chat.api.pojo.request.ChatParseReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.chat.server.service.ChatQueryService;
import com.tencent.supersonic.chat.server.service.ChatStreamService;
import com.tencent.supersonic.chat.server.stream.AgUiEventSink;
import com.tencent.supersonic.chat.server.stream.AgUiSerializer;
import com.tencent.supersonic.chat.server.stream.ChatStreamReq;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.util.ExceptionUtils;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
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
import java.util.concurrent.atomic.AtomicReference;
/**
 * AG-UI 全链路流式编排实现：解析（schema_mapping / intent_parse / sql_generate / sql_correct / sql_translate）→
 * STATE_SNAPSHOT（候选列表）→ 服务端自动执行 top-1（sql_execute）→ TOOL_CALL_RESULT → STATE_DELTA → a2ui 渲染消息 →
 * RUN_FINISHED；任何失败落 RUN_ERROR 并带真实原因。
 *
 * <p>
 * keep-alive 注释行每 15s 一次（小于前端 30s 空闲超时），前端对任意字节重置空闲计时。 runId 幂等：在途 run 的 runId
 * 不允许重复进入。服务端执行永远基于已落库解析，不信任任何前端 SQL。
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
    /** AG-UI 官方 SDK 的 JSON 序列化（@ag-ui/encoder 对齐格式） */
    private final AgUiSerializer serializer = AgUiSerializer.INSTANCE;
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
        sink.send(
                runError(runId, "duplicate_run_id", String.format("runId %s 已在执行中，拒绝重复进入", runId)));
    }
    /**
     * 编排主流程（sink 抽象便于单测断言事件顺序）。 事件顺序契约：RUN_STARTED →
     * TOOL_CALL_*（schema_mapping/intent_parse/sql_generate/ sql_correct/sql_translate）→
     * STATE_SNAPSHOT → TOOL_CALL_*(sql_execute) → TOOL_CALL_RESULT → STATE_DELTA → CUSTOM(a2ui)* →
     * RUN_FINISHED；失败路径落 RUN_ERROR。
     */
    void run(ChatStreamReq req, User user, AgUiEventSink sink) {
        req.applyForwardedProps();
        String runId = req.getRunId();
        Long chatId = req.getChatId() == null ? 0L : req.getChatId().longValue();
        // 本 run 落库的 queryId：失败时用它把 FAILED 终态 + 真实原因写回会话记录
        AtomicReference<Long> queryIdRef = new AtomicReference<>(req.getQueryId());
        // RUN_ERROR 是终态：其后不再发 RUN_FINISHED（AG-UI 语义）
        AtomicBoolean errored = new AtomicBoolean(false);
        AgUiEventSink guarded = event -> {
            if (EventType.RUN_ERROR.equals(event.type())) {
                errored.set(true);
            }
            sink.send(event);
        };
        try {
            guarded.send(new RunStartedEvent(String.valueOf(chatId), runId));
            if (req.getParseId() != null && req.getQueryId() != null
                    && StringUtils.isBlank(req.getQueryText())) {
                // 切换候选 run：入参只带 parseId，服务端取回已落库解析再执行
                runCandidateSwitch(req, user, guarded, queryIdRef);
            } else {
                runFullPipeline(req, user, guarded, queryIdRef);
            }
            if (!errored.get()) {
                guarded.send(new RunFinishedEvent(String.valueOf(chatId), runId));
            }
        } catch (Exception e) {
            log.error("chat stream run failed, runId:{}, queryText:{}", runId, req.getQueryText(),
                    e);
            // RUN_ERROR 是终态：同步落 FAILED 终态 + 真实原因，避免历史记录出现"空结果却无失败原因"的断卡
            markRunFailed(queryIdRef.get(), String.format("执行过程发生异常：%s", e.getMessage()));
            sink.send(runError(runId, "run_failed", String.valueOf(e.getMessage())));
        }
    }
    /** 完整 run：解析 → 阶段事件 → STATE_SNAPSHOT → 自动执行 top-1 */
    private void runFullPipeline(ChatStreamReq req, User user, AgUiEventSink sink,
            AtomicReference<Long> queryIdRef) {
        ChatParseReq parseReq = new ChatParseReq();
        parseReq.setQueryText(req.getQueryText());
        parseReq.setChatId(req.getChatId());
        parseReq.setAgentId(req.getAgentId());
        parseReq.setDataSetId(req.getDataSetId());
        parseReq.setQueryFilters(req.getQueryFilters());
        parseReq.setUser(user);
        parseReq.setDisableLLM(req.isDisableLLM());
        // 流式路径自动执行 top-1：解析候选必须落库（s2_chat_parse），不进反馈交互，
        // 否则 buildExecuteContext 取不到解析信息（内网 Oracle 环境执行 NPE 根因）
        parseReq.setAutoExecute(true);
        ChatParseResp parseResp = chatQueryService.parse(parseReq);
        queryIdRef.set(parseResp.getQueryId());
        if (parseResp.getState() == ParseResp.ParseState.FAILED
                || CollectionUtils.isEmpty(parseResp.getSelectedParses())) {
            // 解析失败：FAILED 终态与真实原因已由 parse 链路落库（issue #53）；
            // 候选为空但未标 FAILED 时补落终态，避免历史记录空卡片无原因
            if (parseResp.getState() != ParseResp.ParseState.FAILED) {
                markRunFailed(parseResp.getQueryId(), StringUtils
                        .defaultIfBlank(parseResp.getErrorMsg(), "no candidate parse produced"));
            }
            sink.send(runError(req.getRunId(), resolveErrorCode(parseResp), StringUtils
                    .defaultIfBlank(parseResp.getErrorMsg(), "no candidate parse produced")));
            return;
        }
        emitParseStageEvents(parseResp, req.getRunId(), sink);
        emitStateSnapshot(parseResp, req.getRunId(), sink);
        SemanticParseInfo top1 = parseResp.getSelectedParses().get(0);
        executeAndRender(parseResp.getQueryId(), top1, parseResp.getSelectedParses(), req, user,
                sink, queryIdRef);
    }
    /** 切换候选 run：只信任服务端落库的解析 */
    private void runCandidateSwitch(ChatStreamReq req, User user, AgUiEventSink sink,
            AtomicReference<Long> queryIdRef) {
        SemanticParseInfo parseInfo =
                chatManageService.getParseInfo(req.getQueryId(), req.getParseId());
        if (parseInfo == null) {
            sink.send(runError(req.getRunId(), "parse_not_found", String
                    .format("queryId=%s parseId=%s 的解析不存在", req.getQueryId(), req.getParseId())));
            return;
        }
        List<SemanticParseInfo> candidates = new ArrayList<>();
        candidates.add(parseInfo);
        emitStateSnapshot(buildCandidateSnapshot(req.getQueryId(), candidates), req.getRunId(),
                sink);
        executeAndRender(req.getQueryId(), parseInfo, candidates, req, user, sink, queryIdRef);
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
        intentMeta.put("queryType",
                top1.getQueryType() == null ? null : top1.getQueryType().name());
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
        sink.send(new ToolCallStartEvent(toolCallId, toolCallName));
        sink.send(new ToolCallArgsEvent(toolCallId, toJson(metadata)));
        sink.send(new ToolCallEndEvent(toolCallId));
    }
    /** sql_execute 的 TOOL_CALL START/ARGS：END 延迟到执行成功后发（异常时不能照常 END） */
    private String emitExecuteToolCallStart(AgUiEventSink sink, Map<String, Object> metadata) {
        String toolCallId = "sql_execute-" + UUID.randomUUID();
        sink.send(new ToolCallStartEvent(toolCallId, "sql_execute"));
        sink.send(new ToolCallArgsEvent(toolCallId, toJson(metadata)));
        return toolCallId;
    }
    private void emitStateSnapshot(ChatParseResp parseResp, String runId, AgUiEventSink sink) {
        emitStateSnapshot(
                buildCandidateSnapshot(parseResp.getQueryId(), parseResp.getSelectedParses()),
                runId, sink);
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
                candidate.put("s2sql",
                        info.getSqlInfo() == null ? null
                                : StringUtils.defaultIfBlank(info.getSqlInfo().getParsedS2SQL(),
                                        info.getSqlInfo().getCorrectedS2SQL()));
                candidate.put("dataSet",
                        info.getDataSet() == null ? null : info.getDataSet().getName());
                candidate.put("dataSetId",
                        info.getDataSet() == null ? null : info.getDataSet().getId());
                candidate.put("queryMode", info.getQueryMode());
                candidate.put("confidence", info.getScore());
                candidateList.add(candidate);
            }
        }
        snapshot.put("candidates", candidateList);
        return snapshot;
    }
    private void emitStateSnapshot(Map<String, Object> snapshot, String runId, AgUiEventSink sink) {
        sink.send(new StateSnapshotEvent(snapshot));
    }
    /** 服务端执行 top-1 并转 A2UI 渲染消息（SQL 只在服务端） */
    private void executeAndRender(Long queryId, SemanticParseInfo parseInfo,
            List<SemanticParseInfo> candidates, ChatStreamReq streamReq, User user,
            AgUiEventSink sink, AtomicReference<Long> queryIdRef) {
        queryIdRef.set(queryId);
        String runId = streamReq.getRunId();
        ChatExecuteReq executeReq = new ChatExecuteReq();
        executeReq.setQueryId(queryId);
        executeReq.setParseId(parseInfo.getId());
        executeReq.setAgentId(streamReq.getAgentId());
        executeReq.setChatId(streamReq.getChatId());
        executeReq.setUser(user);
        executeReq.setSaveAnswer(true);
        executeReq.setQueryText("");
        String sqlExecuteToolCallId = emitExecuteToolCallStart(sink,
                Map.of("queryId", queryId, "parseId", parseInfo.getId()));
        QueryResult queryResult;
        try {
            queryResult = chatQueryService.execute(executeReq);
        } catch (Exception e) {
            // 执行异常：不发 TOOL_CALL_END；FAILED 终态与真实原因由 run() 的统一 catch 落库，
            // 数据库真实错误（如 ORA-32034）原文透传不被掩盖
            throw new RuntimeException(String.format("服务端执行失败：%s", describeRootCause(e)), e);
        }
        if (queryResult == null) {
            markRunFailed(queryId, "服务端执行 top-1 候选失败：无执行结果");
            sink.send(runError(runId, "execute_failed", "服务端执行 top-1 候选失败：无执行结果"));
            return;
        }
        // 执行成功才收 TOOL_CALL_END，随后 TOOL_CALL_RESULT
        sink.send(new ToolCallEndEvent(sqlExecuteToolCallId));
        // TOOL_CALL_RESULT：queryId、行数、列结构（AG-UI content 为 JSON 字符串）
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
                col.put("showType", column.getShowType());
                columns.add(col);
            }
        }
        content.put("columns", columns);
        sink.send(new ToolCallResultEvent("result-" + runId, "sql_execute", toJson(content)));
        // STATE_DELTA：最终 SQL、queryId、执行状态、默认口径等附加信息
        List<JsonPatchOperation> ops = new ArrayList<>();
        ops.add(new JsonPatchOperation("add", "/finalSql", queryResult.getQuerySql()));
        ops.add(new JsonPatchOperation("add", "/queryId", queryResult.getQueryId()));
        ops.add(new JsonPatchOperation("add", "/executeState",
                queryResult.getQueryState() == null ? null : queryResult.getQueryState().name()));
        if (StringUtils.isNotBlank(queryResult.getTextSummary())) {
            ops.add(new JsonPatchOperation("add", "/textSummary", queryResult.getTextSummary()));
        }
        sink.send(new StateDeltaEvent(ops));
        // a2ui 渲染消息（官方 A2UI v1.0 消息，CustomEvent name=a2ui）
        for (Event a2ui : buildA2uiMessages(queryResult, candidates, runId)) {
            sink.send(a2ui);
        }
    }
    /**
     * QueryResult → A2UI v1.0 官方消息（AG-UI CUSTOM name=a2ui 逐条下发）： createSurface（声明扩展目录
     * supersonic:chat）→ updateDataModel（数据与列结构， 组件通过 {"@path"} 绑定引用）→ updateComponents（扁平组件表，root
     * 为必填根组件； 图表/表格组合用标准 Tabs 组件表达「图表 / 数据」两个 Tab，默认第一个 Tab = 图表）。
     *
     * <p>
     * 组件目录：文本 → 标准 Text；Tab/布局 → 标准 Tabs/Column；chart/table/metric_card/ candidate_selector
     * 为扩展组件（目录 supersonic:chat，基于 basic catalog 扩展，见 README A2UI 章节）。
     * </p>
     */
    List<Event> buildA2uiMessages(QueryResult queryResult, List<SemanticParseInfo> candidates,
            String runId) {
        List<Event> events = new ArrayList<>();
        String surfaceId = "chat_" + queryResult.getQueryId();
        // 1) createSurface：分配 surface，声明本 surface 使用的扩展目录
        Map<String, Object> createSurface = new LinkedHashMap<>();
        createSurface.put("surfaceId", surfaceId);
        createSurface.put("catalogId", A2UI_CATALOG_ID);
        createSurface.put("sendDataModel", false);
        events.add(a2uiMessage(runId, a2uiEnvelope("createSurface", createSurface)));
        // 2) updateDataModel：数据与列结构放 dataModel，组件只做绑定
        Map<String, Object> dataModel = buildDataModel(queryResult, candidates);
        Map<String, Object> updateDataModel = new LinkedHashMap<>();
        updateDataModel.put("surfaceId", surfaceId);
        updateDataModel.put("path", "/");
        updateDataModel.put("value", dataModel);
        events.add(a2uiMessage(runId, a2uiEnvelope("updateDataModel", updateDataModel)));
        // 3) updateComponents：扁平组件表（root 必填），图表+表格 → 标准 Tabs「图表 / 数据」
        Map<String, Object> updateComponents = new LinkedHashMap<>();
        updateComponents.put("surfaceId", surfaceId);
        updateComponents.put("components", buildComponents(queryResult, candidates));
        events.add(a2uiMessage(runId, a2uiEnvelope("updateComponents", updateComponents)));
        return events;
    }
    /** A2UI 扩展目录 id：基于官方 basic catalog 扩展 Chart/Table/MetricCard/CandidateSelector */
    static final String A2UI_CATALOG_ID = "supersonic:chat";
    private Map<String, Object> a2uiEnvelope(String messageKey, Map<String, Object> payload) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("version", "1.0");
        message.put(messageKey, payload);
        return message;
    }
    /** surface dataModel：数据（行/列/图表类型/文本摘要/单指标/候选）都在这里，组件用 @path 绑定 */
    private Map<String, Object> buildDataModel(QueryResult queryResult,
            List<SemanticParseInfo> candidates) {
        Long queryId = queryResult.getQueryId();
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("queryId", queryId);
        model.put("chartType", recommendChartType(queryResult));
        model.put("columns", columnPayload(queryResult));
        model.put("rows", queryResult.getQueryResults() == null ? new ArrayList<>()
                : queryResult.getQueryResults());
        if (StringUtils.isNotBlank(queryResult.getTextSummary())) {
            model.put("textSummary", queryResult.getTextSummary());
        }
        int rowCount = rowCount(queryResult);
        // 与组件表同口径：无维度的纯单指标才输出 metric 汇总节点
        if (rowCount == 1 && isSingleMetric(queryResult) && !hasCategoryColumn(queryResult)) {
            Map<String, Object> metric = new LinkedHashMap<>();
            metric.put("title", metricTitle(queryResult));
            metric.put("value", firstValue(queryResult));
            model.put("metric", metric);
        }
        Map<String, Object> parseInfo = buildParseInfoNode(queryResult, candidates);
        if (!parseInfo.isEmpty()) {
            model.put("parseInfo", parseInfo);
        }
        if (candidates != null && candidates.size() > 1) {
            List<Map<String, Object>> cands = new ArrayList<>();
            for (SemanticParseInfo info : candidates) {
                Map<String, Object> cand = new LinkedHashMap<>();
                cand.put("parseId", info.getId());
                cand.put("s2sql",
                        info.getSqlInfo() == null ? null : info.getSqlInfo().getParsedS2SQL());
                cand.put("dataSet", info.getDataSet() == null ? null : info.getDataSet().getName());
                cands.add(cand);
            }
            model.put("candidates", cands);
        }
        return model;
    }
    /** parseInfo 节点：召回指标/维度、LLM 原始 S2SQL、修正 S2SQL、最终执行 SQL（供信息 Tab 绑定） */
    private Map<String, Object> buildParseInfoNode(QueryResult queryResult,
            List<SemanticParseInfo> candidates) {
        Map<String, Object> parseInfo = new LinkedHashMap<>();
        SemanticParseInfo top1 =
                candidates == null || candidates.isEmpty() ? null : candidates.get(0);
        if (top1 != null) {
            parseInfo.put("queryMode", top1.getQueryMode());
            if (top1.getSqlInfo() != null) {
                parseInfo.put("parsedS2SQL", top1.getSqlInfo().getParsedS2SQL());
                parseInfo.put("correctedS2SQL", top1.getSqlInfo().getCorrectedS2SQL());
            }
            List<String> metrics = new ArrayList<>();
            List<String> dimensions = new ArrayList<>();
            if (top1.getElementMatches() != null) {
                for (SchemaElementMatch match : top1.getElementMatches()) {
                    SchemaElement element = match == null ? null : match.getElement();
                    if (element == null || StringUtils.isBlank(element.getName())) {
                        continue;
                    }
                    String name = element.getName();
                    String type = element.getType() == null ? "" : element.getType().name();
                    if (type.toUpperCase().contains("METRIC")) {
                        if (!metrics.contains(name)) {
                            metrics.add(name);
                        }
                    } else if (type.toUpperCase().contains("DIMENSION")) {
                        if (!dimensions.contains(name)) {
                            dimensions.add(name);
                        }
                    }
                }
            }
            parseInfo.put("metrics", metrics);
            parseInfo.put("dimensions", dimensions);
        }
        parseInfo.put("finalSql", queryResult.getQuerySql());
        return parseInfo;
    }
    /** 扁平组件表：root 必填；内容组件（Tabs/Text/MetricCard）+ 可选 CandidateSelector */
    private List<Map<String, Object>> buildComponents(QueryResult queryResult,
            List<SemanticParseInfo> candidates) {
        Long queryId = queryResult.getQueryId();
        List<Map<String, Object>> components = new ArrayList<>();
        boolean hasText = StringUtils.isNotBlank(queryResult.getTextSummary());
        // #71：单指标「无维度」才折叠成纯数字指标卡；带下钻维度（如「哪位用户的消息最多」→
        // 用户名+消息数）时维度值是答案的一部分，必须走表格形态把维度列渲染进 DOM
        boolean hasMetric = rowCount(queryResult) == 1 && isSingleMetric(queryResult)
                && !hasCategoryColumn(queryResult);
        boolean hasSelector = candidates != null && candidates.size() > 1;
        Map<String, Object> root;
        String selectorId = "selector_" + queryId;
        if (hasText) {
            // 标准 Text 组件（markdown 内容），文本通过 @path 绑定 dataModel
            Map<String, Object> text = a2uiComponent("Text", "text_" + queryId);
            text.put("text", binding("/textSummary"));
            components.add(text);
            root = columnRoot("text_" + queryId, hasSelector, selectorId);
        } else if (hasMetric) {
            Map<String, Object> metric = a2uiComponent("MetricCard", "metric_" + queryId);
            metric.put("queryId", queryId);
            metric.put("title", binding("/metric/title"));
            metric.put("value", binding("/metric/value"));
            components.add(metric);
            root = columnRoot("metric_" + queryId, hasSelector, selectorId);
        } else {
            // 标准 Tabs 组件表达「图表 / 数据」分组：默认第一个 Tab = 图表
            Map<String, Object> chart = a2uiComponent("Chart", "chart_" + queryId);
            chart.put("queryId", queryId);
            chart.put("chartType", binding("/chartType"));
            chart.put("columns", binding("/columns"));
            chart.put("rows", binding("/rows"));
            components.add(chart);
            Map<String, Object> table = a2uiComponent("Table", "table_" + queryId);
            table.put("queryId", queryId);
            table.put("columns", binding("/columns"));
            table.put("rows", binding("/rows"));
            components.add(table);
            Map<String, Object> tabs = a2uiComponent("Tabs", "result_tabs_" + queryId);
            tabs.put("tabs", infoTabs(queryId));
            components.add(tabs);
            root = columnRoot("result_tabs_" + queryId, hasSelector, selectorId);
            // 信息 Tab 内容组件（召回信息 / LLM 解析 S2SQL / 修正 S2SQL / 最终执行 SQL）
            components.addAll(infoTabComponents(queryId));
        }
        if (hasSelector) {
            Map<String, Object> selector = a2uiComponent("CandidateSelector", selectorId);
            selector.put("candidates", binding("/candidates"));
            components.add(selector);
        }
        components.add(root);
        return components;
    }
    /**
     * 信息 Tabs：图表（默认）/ 数据 / 召回信息 / LLM 解析 S2SQL / 修正 S2SQL / 最终执行 SQL。 组件 id 与 surfaceId
     * 稳定，dataModel 绑定可被后续 updateComponents/updateDataModel 原地刷新。
     */
    private List<Map<String, Object>> infoTabs(Long queryId) {
        List<Map<String, Object>> tabs = new ArrayList<>();
        tabs.add(tab("图表", "chart_" + queryId));
        tabs.add(tab("数据", "table_" + queryId));
        tabs.add(tab("召回信息", "recall_" + queryId));
        tabs.add(tab("LLM解析S2SQL", "parsed_sql_" + queryId));
        tabs.add(tab("修正S2SQL", "corrected_sql_" + queryId));
        tabs.add(tab("最终执行SQL", "final_sql_" + queryId));
        return tabs;
    }
    private Map<String, Object> tab(String title, String childId) {
        Map<String, Object> tab = new LinkedHashMap<>();
        tab.put("title", title);
        tab.put("child", childId);
        return tab;
    }
    /** 信息 Tab 内容组件：RecallInfo + 三个 SqlView（修正 S2SQL 可编辑并重新执行） */
    private List<Map<String, Object>> infoTabComponents(Long queryId) {
        List<Map<String, Object>> components = new ArrayList<>();
        Map<String, Object> recall = a2uiComponent("RecallInfo", "recall_" + queryId);
        recall.put("queryId", queryId);
        recall.put("metrics", binding("/parseInfo/metrics"));
        recall.put("dimensions", binding("/parseInfo/dimensions"));
        components.add(recall);
        Map<String, Object> parsedSql = a2uiComponent("SqlView", "parsed_sql_" + queryId);
        parsedSql.put("queryId", queryId);
        parsedSql.put("label", "LLM解析S2SQL");
        parsedSql.put("sql", binding("/parseInfo/parsedS2SQL"));
        components.add(parsedSql);
        Map<String, Object> correctedSql = a2uiComponent("SqlView", "corrected_sql_" + queryId);
        correctedSql.put("queryId", queryId);
        correctedSql.put("label", "修正S2SQL");
        correctedSql.put("sql", binding("/parseInfo/correctedS2SQL"));
        correctedSql.put("editable", true);
        components.add(correctedSql);
        Map<String, Object> finalSql = a2uiComponent("SqlView", "final_sql_" + queryId);
        finalSql.put("queryId", queryId);
        finalSql.put("label", "最终执行SQL");
        finalSql.put("sql", binding("/parseInfo/finalSql"));
        components.add(finalSql);
        return components;
    }
    /** root：标准 Column（垂直布局），child 为内容组件 id，可再挂 CandidateSelector */
    private Map<String, Object> columnRoot(String childId, boolean withSelector,
            String selectorId) {
        Map<String, Object> root = a2uiComponent("Column", "root");
        List<String> children = new ArrayList<>();
        children.add(childId);
        if (withSelector) {
            children.add(selectorId);
        }
        root.put("children", children);
        return root;
    }
    /** {"@path": ...} DataBinding：引用 surface dataModel 的 JSON Pointer */
    private Map<String, Object> binding(String path) {
        return new LinkedHashMap<>(Map.of("@path", path));
    }
    private Map<String, Object> a2uiComponent(String componentType, String id) {
        Map<String, Object> component = new LinkedHashMap<>();
        component.put("id", id);
        component.put("component", componentType);
        return component;
    }
    private boolean hasCategoryColumn(QueryResult queryResult) {
        List<QueryColumn> columns = queryResult.getQueryColumns();
        if (columns == null || columns.isEmpty()) {
            return false;
        }
        for (QueryColumn column : columns) {
            if (column != null && StringUtils.isNotBlank(column.getType())
                    && !isNumericType(column.getType())) {
                return true;
            }
        }
        boolean hasCategoryMark = columns.stream().anyMatch(column -> column != null
                && "CATEGORY".equalsIgnoreCase(column.getShowType()));
        boolean hasNumericColumn = columns.stream().anyMatch(column -> column != null
                && StringUtils.isNotBlank(column.getType()) && isNumericType(column.getType()));
        return hasCategoryMark && hasNumericColumn && columns.size() > 1;
    }

    private boolean isNumericType(String type) {
        return StringUtils.containsIgnoreCase(type, "number")
                || StringUtils.containsIgnoreCase(type, "int")
                || StringUtils.containsIgnoreCase(type, "decimal")
                || StringUtils.containsIgnoreCase(type, "double")
                || StringUtils.containsIgnoreCase(type, "float");
    }

    private boolean isSingleMetric(QueryResult queryResult) {
        List<QueryColumn> columns = queryResult.getQueryColumns();
        if (columns == null || columns.isEmpty() || columns.size() > 2) {
            return false;
        }
        // 指标列约定为末列：1 列（纯聚合，如 COUNT(*)）或 2 列（维度+指标）均视为单指标
        return isNumericType(columns.get(columns.size() - 1).getType());
    }

    private String metricTitle(QueryResult queryResult) {
        List<QueryColumn> columns = queryResult.getQueryColumns();
        return columns.get(columns.size() - 1).getName();
    }
    private Object firstValue(QueryResult queryResult) {
        Map<String, Object> row = queryResult.getQueryResults().get(0);
        List<QueryColumn> columns = queryResult.getQueryColumns();
        String bizName = columns.get(columns.size() - 1).getBizName();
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
                col.put("showType", column.getShowType());
                columns.add(col);
            }
        }
        return columns;
    }
    private Event a2uiMessage(String runId, Map<String, Object> message) {
        return new CustomEvent(AgUiSerializer.A2UI_CUSTOM_NAME, message);
    }
    /** RUN_ERROR：真实错误码与原因 */
    private RunErrorEvent runError(String runId, String code, String message) {
        return new RunErrorEvent(message, code, null, null);
    }
    /** 优先展示根因帧（如 ORA-32034 原文），不被链尾 NPE/包装异常掩盖 */
    private String describeRootCause(Exception e) {
        String described = ExceptionUtils.describeFrame(ExceptionUtils.mostRelevantCause(e));
        return StringUtils.defaultIfBlank(described, e.getMessage());
    }
    /**
     * 失败 run 落 FAILED 终态 + 真实原因（沿用 issue #53 的超时/失败反馈机制）： 历史记录刷新后按 FAILED 展示真实原因，而不是空结果误报"数据查询失败"。
     */
    private void markRunFailed(Long queryId, String message) {
        if (queryId == null || StringUtils.isBlank(message)) {
            return;
        }
        try {
            ChatParseResp failedResp = new ChatParseResp(queryId);
            failedResp.setSelectedParses(new ArrayList<>());
            failedResp.setState(ParseResp.ParseState.FAILED);
            failedResp.setErrorMsg(StringUtils.abbreviate(message, 1900));
            chatManageService.updateParseResult(failedResp);
        } catch (Exception e) {
            log.warn("mark run failed failed, queryId:{}", queryId, e);
        }
    }
    /**
     * 历史重建：由已持久化的 QueryResult + 候选解析，确定性重建与直播 run 完全一致的 A2UI v1.0 消息序列（同样的 surfaceId chat_<queryId>
     * / 组件 id / dataModel）。
     */
    @Override
    public List<Map<String, Object>> rebuildA2uiMessages(QueryResult queryResult,
            List<SemanticParseInfo> candidates) {
        List<Map<String, Object>> messages = new ArrayList<>();
        if (queryResult == null || queryResult.getQueryId() == null) {
            return messages;
        }
        try {
            for (Event event : buildA2uiMessages(queryResult, candidates, "history-rebuild")) {
                if (event instanceof CustomEvent custom
                        && AgUiSerializer.A2UI_CUSTOM_NAME.equals(custom.name())
                        && custom.value() instanceof Map) {
                    messages.add((Map<String, Object>) custom.value());
                }
            }
        } catch (Exception e) {
            log.warn("rebuild a2ui messages failed, queryId:{}", queryResult.getQueryId(), e);
        }
        return messages;
    }
    private void emitToolCallWithRunId(String runId, AgUiEventSink sink, String toolCallName,
            Map<String, Object> metadata) {
        String toolCallId = toolCallName + "-" + UUID.randomUUID();
        sink.send(new ToolCallStartEvent(toolCallId, toolCallName));
        sink.send(new ToolCallArgsEvent(toolCallId, toJson(metadata)));
        sink.send(new ToolCallEndEvent(toolCallId));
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
    private void sendEvent(SseEmitter emitter, AtomicBoolean closed, Event event) {
        if (closed.get()) {
            return;
        }
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().data(serializer.serialize(event),
                        MediaType.APPLICATION_JSON));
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