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
import com.tencent.supersonic.chat.api.pojo.request.ChatQueryDataReq;
import com.tencent.supersonic.chat.api.pojo.response.ChatParseResp;
import com.tencent.supersonic.chat.api.pojo.response.QueryResult;
import com.tencent.supersonic.chat.server.persistence.dataobject.ChatQueryDO;
import com.tencent.supersonic.chat.server.pojo.session.ChatNodeTypes;
import com.tencent.supersonic.chat.server.service.ChatManageService;
import com.tencent.supersonic.chat.server.service.ChatQueryService;
import com.tencent.supersonic.chat.server.service.ChatSessionTreeService;
import com.tencent.supersonic.chat.server.service.ChatStreamService;
import com.tencent.supersonic.chat.server.stream.AgUiEventSink;
import com.tencent.supersonic.chat.server.stream.AgUiSerializer;
import com.tencent.supersonic.chat.server.stream.ChatStreamReq;
import com.tencent.supersonic.chat.server.stream.SessionTreeRecorder;
import com.tencent.supersonic.common.e2e.E2eScenarioContext;
import com.tencent.supersonic.common.pojo.DateConf;
import com.tencent.supersonic.common.pojo.QueryColumn;
import com.tencent.supersonic.common.pojo.User;
import com.tencent.supersonic.common.util.ExceptionUtils;
import com.tencent.supersonic.headless.api.pojo.SchemaElement;
import com.tencent.supersonic.headless.api.pojo.SchemaElementMatch;
import com.tencent.supersonic.headless.api.pojo.SemanticParseInfo;
import com.tencent.supersonic.headless.api.pojo.response.ParseResp;
import com.tencent.supersonic.headless.api.pojo.response.ParseTimeCostResp;
import com.tencent.supersonic.headless.api.pojo.response.QueryState;
import com.tencent.supersonic.headless.chat.parser.llm.LlmStreamEventPublisher;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.HashSet;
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

    /** A2UI 扩展目录 id：supersonicCatalog.tsx 定义的命名空间目录（WorkflowNode/ResultView 等） */
    static final String A2UI_CATALOG_ID = "supersonic:chat";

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

    /** 会话树写入路径（issue #75）：append-only 节点树，失败不影响流式主链路 */
    @Autowired
    private SessionTreeRecorder sessionTreeRecorder;

    @Autowired
    private ChatSessionTreeService chatSessionTreeService;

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

        // e2e 场景透传：X-E2E-Scenario 在 HTTP 线程上由 E2eScenarioFilter 读入，解析在 STREAM_EXECUTOR
        // 工作线程执行，提交前快照、任务内回填（LLM replay 按场景匹配金样，见 E2eLlmReplaySupport）
        String e2eScenario = E2eScenarioContext.capture();
        STREAM_EXECUTOR.submit(() -> {
            E2eScenarioContext.set(e2eScenario);
            try {
                run(req, user, event -> sendEvent(emitter, closed, event));
            } finally {
                E2eScenarioContext.clear();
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
        // item 58：editedStatement 服务端长度上限——超限截断+记日志，保证 correct_sql ui-action 节点
        // 仍写入（不因超长 payload 写库失败被 onRunStart catch 静默吞掉）；文本不进执行链路
        String editedStatement = req.getEditedStatement();
        if (editedStatement != null
                && editedStatement.length() > ChatStreamReq.MAX_EDITED_STATEMENT_LENGTH) {
            log.warn("editedStatement exceeds server limit, truncated, runId:{}, originalChars:{}",
                    req.getRunId(), editedStatement.length());
            req.setEditedStatement(ChatStreamReq.limitEditedStatement(editedStatement));
        }
        // correct/切换候选重执行请求可能缺 agentId（开放接口/e2e 直连，item 55）：
        // 从已落库 query（s2_chat_query.agent_id）反查补齐，保证会话树与服务端执行拿到同一 agent，
        // 不再以 null agentId 流入 ExecuteContext（SqlExecutor NPE 根因）。尽力而为：
        // 反查失败只记日志不阻断流，由执行侧 buildExecuteContext 兑现明确业务错误
        if (req.getAgentId() == null && req.getQueryId() != null) {
            try {
                ChatQueryDO storedQuery = chatManageService.getChatQueryDO(req.getQueryId());
                if (storedQuery != null && storedQuery.getAgentId() != null) {
                    req.setAgentId(storedQuery.getAgentId());
                }
            } catch (Exception e) {
                log.warn("chat stream backfill agentId failed, queryId:{}", req.getQueryId(), e);
            }
        }
        String runId = req.getRunId();
        Long chatId = req.getChatId() == null ? 0L : req.getChatId().longValue();
        // 会话树写入路径（issue #75）：fork 语义（ui-action → system hash 检测 → run:started），
        // 记录失败只记日志不影响流。editedStatement 仅用于会话树 correct_sql ui-action 记录
        // （item 55：聊天卡片无 SQL 编辑入口（fix #5），开放接口/e2e 可传），执行链路仍只信任已落库解析
        sessionTreeRecorder.onRunStart(chatId, req.getAgentId(), runId, req.getQueryId(),
                req.getParseId(), req.getQueryText(), req.getEditedStatement(),
                req.getForwardedProps(), user);
        // RUN_ERROR 是终态：其后不再发 RUN_FINISHED（AG-UI 语义）
        AtomicBoolean errored = new AtomicBoolean(false);
        // 本 run 落库的 queryId：失败时用它把 FAILED 终态 + 真实原因写回会话记录
        AtomicReference<Long> queryIdRef = new AtomicReference<>(req.getQueryId());
        AgUiEventSink guarded = event -> {
            if (EventType.RUN_ERROR.equals(event.type())) {
                errored.set(true);
                sessionTreeRecorder.onRunError(chatId, runId, errorCodeOf(event),
                        errorMessageOf(event), null, queryIdRef.get(), user);
            } else if (EventType.RUN_FINISHED.equals(event.type())) {
                sessionTreeRecorder.onRunFinished(chatId, runId, queryIdRef.get(), user);
            }
            if (event instanceof CustomEvent customEvent
                    && AgUiSerializer.A2UI_CUSTOM_NAME.equals(customEvent.name())) {
                sessionTreeRecorder.onA2uiMessage(chatId, runId, asMap(customEvent.value()), user);
            }
            sink.send(event);
        };
        try {
            guarded.send(new RunStartedEvent(String.valueOf(chatId), runId));

            if (req.getParseId() != null && req.getQueryId() != null
                    && (req.getDateInfo() != null || isNotEmpty(req.getDimensionFilters()))) {
                // 重新查询 run（聊天 UI 同步重查唯一入口）：已落库解析 + 服务端覆盖日期/筛选后重查
                runRequery(req, user, guarded, queryIdRef);
            } else if (req.getParseId() != null && req.getQueryId() != null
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

    private String describeRootCause(Exception e) {
        String described = ExceptionUtils.describeFrame(ExceptionUtils.mostRelevantCause(e));
        return StringUtils.defaultIfBlank(described, e.getMessage());
    }

    /** 先落会话记录（questionId 预分配）：失败或非法 id 只记日志，回退 parse 内部创建（返回 null） */
    private Long tryCreateChatQuery(ChatParseReq parseReq) {
        try {
            Long queryId = chatManageService.createChatQuery(parseReq);
            if (queryId != null && queryId > 0) {
                parseReq.setQueryId(queryId);
                return queryId;
            }
            return null;
        } catch (Exception e) {
            log.warn(
                    "pre-create chat query failed, fallback to parse-internal creation, "
                            + "chatId:{}, agentId:{}",
                    parseReq.getChatId(), parseReq.getAgentId(), e);
            return null;
        }
    }

    /**
     * 完整 run：解析 → 逐节点 a2ui（思考过程置顶 → 意图解析 → SQL 生成 → STATE_SNAPSHOT → 数据查询）。 thinking
     * 节点在解析开始前先出现（思考中…），解析完成后折叠为已完成并补耗时；解析失败时 思考过程保留、意图解析节点带原因，后续节点不下发。
     */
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

        // item 37：先落会话记录拿到 questionId，解析期间的大模型流式增量（LlmStreamEventPublisher 按
        // questionId 关联）才能路由进本 run 的 SSE；失败时回退 parse 内部创建（行为等同旧链路）
        Long preCreatedQueryId = tryCreateChatQuery(parseReq);
        // 思考过程流式透传（item 37）：协议选型沿用 AG-UI 既有 TOOL_CALL_* 语义——解析开始前发
        // TOOL_CALL_START(toolCallName=thinking)，解析链路的每个模型增量块发一条 TOOL_CALL_ARGS
        // delta（正文原文，非 JSON），解析结束发 TOOL_CALL_END；前端状态机按 toolCallId 只累积
        // thinking 工具的 delta 为 thinkingText，与阶段元数据整包 ARGS 互不混淆
        String thinkingToolCallId = null;
        StringBuilder thinkingBuffer = new StringBuilder();
        if (preCreatedQueryId != null) {
            final String thinkingCallId = "thinking-" + req.getRunId();
            thinkingToolCallId = thinkingCallId;
            sink.send(new ToolCallStartEvent(thinkingCallId, "thinking"));
            LlmStreamEventPublisher.addListener(preCreatedQueryId,
                    new LlmStreamEventPublisher.Listener() {
                        @Override
                        public void onMessageDelta(String content) {
                            if (StringUtils.isNotEmpty(content)) {
                                thinkingBuffer.append(content);
                                sink.send(new ToolCallArgsEvent(thinkingCallId, content));
                            }
                        }

                        @Override
                        public void onError(String code, String message) {
                            // 流错误不单独上送：解析终态（成功/FAILED+原因）由 parse 链路统一反馈
                        }
                    });
        }
        // 思考节点先于解析出现（surface + 思考中状态），大模型流式期间前端可见「思考中」
        A2uiComposer composer;
        if (preCreatedQueryId != null) {
            Map<String, Object> baseModel = new LinkedHashMap<>();
            baseModel.put("queryId", preCreatedQueryId);
            if (StringUtils.isNotBlank(req.getQueryText())) {
                baseModel.put("queryText", req.getQueryText());
            }
            composer = new A2uiComposer(preCreatedQueryId, baseModel, req.getRunId());
            composer.emitThinkingNode(sink);
        } else {
            composer = null;
        }
        ChatParseResp parseResp;
        try {
            parseResp = chatQueryService.parse(parseReq);
        } finally {
            LlmStreamEventPublisher.removeListeners(preCreatedQueryId);
        }
        if (thinkingToolCallId != null) {
            sink.send(new ToolCallEndEvent(thinkingToolCallId));
        }
        queryIdRef.set(parseResp.getQueryId());
        if (composer == null) {
            Map<String, Object> baseModel = new LinkedHashMap<>();
            baseModel.put("queryId", parseResp.getQueryId());
            if (StringUtils.isNotBlank(req.getQueryText())) {
                baseModel.put("queryText", req.getQueryText());
            }
            composer = new A2uiComposer(parseResp.getQueryId(), baseModel, req.getRunId());
        }
        if (parseResp.getState() == ParseResp.ParseState.FAILED
                || CollectionUtils.isEmpty(parseResp.getSelectedParses())) {
            // 解析失败：FAILED 终态与真实原因已由 parse 链路落库（issue #53）；
            // 候选为空但未标 FAILED 时补落终态，避免历史记录空卡片无原因
            if (parseResp.getState() != ParseResp.ParseState.FAILED) {
                markRunFailed(parseResp.getQueryId(), StringUtils
                        .defaultIfBlank(parseResp.getErrorMsg(), "no candidate parse produced"));
            }
            composer.mergeParseError(parseResp.getErrorMsg());
            composer.finalizeThinking();
            composer.emitIntentNode(null, parseCostMsOf(parseResp), sink);
            sink.send(runError(req.getRunId(), resolveErrorCode(parseResp), StringUtils
                    .defaultIfBlank(parseResp.getErrorMsg(), "no candidate parse produced")));
            return;
        }

        SemanticParseInfo top1 = parseResp.getSelectedParses().get(0);
        Long chatId = req.getChatId() == null ? 0L : req.getChatId().longValue();
        // 会话树：user 消息（问题 + system-reminder）→ assistant（LLM 调用整段落库，issue #75）
        sessionTreeRecorder.onUserMessage(chatId, req.getRunId(), req.getQueryText(),
                buildSystemReminder(top1), user);
        sessionTreeRecorder.onAssistantParse(chatId, req.getRunId(), parseResp, user);
        // 解析完成：parseInfo（含耗时）并入 dataModel，流式思考文本并入 thinking 终态
        // （LLMResp.thought 为终态解释，优先于原始增量文本）
        composer.mergeParseMeta(parseResp, top1);

        // 节点 1：意图解析（schema_mapping / intent_parse 阶段事件 → a2ui 节点出现）
        ParseTimeCostResp timeCost = parseResp.getParseTimeCost();
        Long parseCostMs =
                timeCost != null && timeCost.getParseTime() > 0 ? timeCost.getParseTime() : null;
        Long sqlCostMs =
                timeCost != null && timeCost.getSqlTime() > 0 ? timeCost.getSqlTime() : null;
        composer.emitIntentNode(top1, parseCostMs, sink);
        composer.mergeStreamingThinking(thinkingBuffer.toString());
        emitIntentStageEvents(parseResp, req.getRunId(), sink);

        // 节点 2：SQL 生成（sql_generate / sql_correct / sql_translate 阶段事件 → a2ui 节点出现，默认折叠）
        emitSqlStageEvents(parseResp, req.getRunId(), sink);
        composer.emitSqlNode(top1, sqlCostMs, sink);

        emitStateSnapshot(parseResp, req.getRunId(), sink);
        // 会话树：state + 每候选一个分支节点（parent=state 节点，issue #75）
        sessionTreeRecorder.onStateSnapshot(chatId, req.getRunId(), parseResp, user);
        try {
            executeAndRender(parseResp.getQueryId(), top1, parseResp.getSelectedParses(), req, user,
                    sink, composer, queryIdRef);
        } catch (Exception e) {
            // 执行失败：数据查询节点保留并显示红色错误 + 真实原因（「再试一次」由前端提供）
            composer.emitResultError(describeRootCause(e), sink);
            throw e;
        }
    }

    /**
     * 重新查询 run：已落库解析 + 服务端覆盖日期/维度筛选后重查（聊天 UI 不再走同步 queryData； SQL 编辑一律不接受，永远执行服务端已落库解析，无任意 SQL
     * 执行入口）
     */
    private void runRequery(ChatStreamReq req, User user, AgUiEventSink sink,
            AtomicReference<Long> queryIdRef) {
        SemanticParseInfo parseInfo =
                chatManageService.getParseInfo(req.getQueryId(), req.getParseId());
        if (parseInfo == null) {
            sink.send(runError(req.getRunId(), "parse_not_found", String
                    .format("queryId=%s parseId=%s 的解析不存在", req.getQueryId(), req.getParseId())));
            return;
        }
        queryIdRef.set(req.getQueryId());
        ChatQueryDataReq dataReq = new ChatQueryDataReq();
        dataReq.setQueryId(req.getQueryId());
        dataReq.setParseId(req.getParseId());
        dataReq.setUser(user);
        if (req.getDateInfo() != null) {
            dataReq.setDateInfo(req.getDateInfo());
        }
        if (isNotEmpty(req.getDimensionFilters())) {
            dataReq.setDimensionFilters(new HashSet<>(req.getDimensionFilters()));
        }
        String toolCallId = emitExecuteToolCallStart(sink,
                Map.of("queryId", req.getQueryId(), "parseId", req.getParseId(), "requery", true));
        A2uiComposer composer =
                new A2uiComposer(req.getQueryId(), new LinkedHashMap<>(), req.getRunId());
        composer.emitIntentNode(parseInfo, null, sink);
        composer.emitSqlNode(parseInfo, null, sink);
        composer.emitResultNodeSkeleton(parseInfo, sink);
        long start = System.nanoTime();
        QueryResult queryResult;
        try {
            Object res = chatQueryService.queryData(dataReq, user);
            queryResult = res instanceof QueryResult ? (QueryResult) res : null;
        } catch (Exception e) {
            // 会话树：toolResult:error（真实原因，issue #75）
            sessionTreeRecorder.onToolResult(
                    req.getChatId() == null ? 0L : req.getChatId().longValue(), req.getRunId(),
                    toolCallId, "sql_execute", "error", describeRootCause(e),
                    (System.nanoTime() - start) / 1_000_000L, user);
            composer.emitResultError(describeRootCause(e), sink);
            throw new RuntimeException(String.format("重新查询失败：%s", describeRootCause(e)), e);
        }
        long queryCostMs = (System.nanoTime() - start) / 1_000_000L;
        if (queryResult == null) {
            sink.send(runError(req.getRunId(), "requery_failed", "重新查询失败：无执行结果"));
            return;
        }
        // 底层执行失败（errorMsg 带数据库真实错误，如 ORA-00907）：数据查询节点渲染失败态，
        // 不再按成功空结果渲染导致前端永远"数据查询中"
        if (isQueryFailed(queryResult)) {
            String message = String.format("重新查询失败：%s", describeQueryFailure(queryResult));
            composer.emitResultError(message, sink);
            markRunFailed(req.getQueryId(), message);
            sink.send(runError(req.getRunId(), "requery_failed", message));
            return;
        }
        queryResult.setQueryId(req.getQueryId());
        sink.send(new ToolCallEndEvent(toolCallId));
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("queryId", req.getQueryId());
        content.put("rowCount",
                queryResult.getQueryResults() == null ? 0 : queryResult.getQueryResults().size());
        sink.send(new ToolCallResultEvent("result-" + req.getRunId(), "sql_execute",
                toJson(content)));
        // 会话树：toolResult（重查成功，issue #75）
        sessionTreeRecorder.onToolResult(req.getChatId() == null ? 0L : req.getChatId().longValue(),
                req.getRunId(), toolCallId, "sql_execute", "success", content, queryCostMs, user);
        composer.mergeResultData(queryResult, null, queryCostMs);
        composer.emitDataModel(sink);
        List<JsonPatchOperation> ops = new ArrayList<>();
        ops.add(new JsonPatchOperation("add", "/finalSql", queryResult.getQuerySql()));
        ops.add(new JsonPatchOperation("add", "/queryId", req.getQueryId()));
        ops.add(new JsonPatchOperation("add", "/executeState",
                queryResult.getQueryState() == null ? null : queryResult.getQueryState().name()));
        sink.send(new StateDeltaEvent(ops));
        composer.emitFinalComponents(queryResult, sink);
    }

    private boolean isNotEmpty(java.util.Collection<?> collection) {
        return collection != null && !collection.isEmpty();
    }

    /**
     * 底层查询失败判定（包可见便于单测）：JdbcExecutor 会把 SQL 执行异常放进 errorMsg 后正常返回 （queryState 可能仍被上游标成
     * SUCCESS），此时不能当空结果渲染。有数据行则视为部分成功（如 附带翻译告警的查询），仍按数据展示。
     */
    static boolean isQueryFailed(QueryResult queryResult) {
        if (queryResult == null) {
            return true;
        }
        if (CollectionUtils.isNotEmpty(queryResult.getQueryResults())) {
            return false;
        }
        return queryResult.getQueryState() != QueryState.SUCCESS
                || StringUtils.isNotBlank(queryResult.getErrorMsg());
    }

    /** 执行失败的可读原因（包可见便于单测）：优先透出数据库真实错误（如 ORA-00907） */
    static String describeQueryFailure(QueryResult queryResult) {
        if (queryResult == null) {
            return "服务端执行 top-1 候选失败：无执行结果";
        }
        if (StringUtils.isNotBlank(queryResult.getErrorMsg())) {
            return String.format("SQL 执行失败：%s", queryResult.getErrorMsg());
        }
        return String.format("执行失败（queryState=%s）", queryResult.getQueryState() == null ? "UNKNOWN"
                : queryResult.getQueryState().name());
    }

    /** 切换候选 run：只信任服务端落库的解析（同样按 思考/意图解析 → SQL 生成 → 数据查询 逐节点下发） */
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
        Map<String, Object> snapshot = buildCandidateSnapshot(req.getQueryId(), candidates);
        emitStateSnapshot(snapshot, req.getRunId(), sink);
        // 会话树：state + 候选分支节点（切候选 run 也落 state/candidate，issue #75）
        ChatParseResp switchResp = new ChatParseResp(req.getQueryId());
        switchResp.setSelectedParses(candidates);
        sessionTreeRecorder.onStateSnapshot(
                req.getChatId() == null ? 0L : req.getChatId().longValue(), req.getRunId(),
                switchResp, user);
        Map<String, Object> dataModel = new LinkedHashMap<>();
        dataModel.put("queryId", req.getQueryId());
        dataModel.put("candidates", snapshot.get("candidates"));
        A2uiComposer composer = new A2uiComposer(req.getQueryId(), dataModel, req.getRunId());
        composer.emitIntentNode(parseInfo, null, sink);
        composer.emitSqlNode(parseInfo, null, sink);
        try {
            executeAndRender(req.getQueryId(), parseInfo, candidates, req, user, sink, composer,
                    queryIdRef);
        } catch (Exception e) {
            composer.emitResultError(describeRootCause(e), sink);
            throw e;
        }
    }

    /** 意图解析阶段 → TOOL_CALL 事件序列（schema_mapping / intent_parse） */
    private void emitIntentStageEvents(ChatParseResp parseResp, String runId, AgUiEventSink sink) {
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

        for (Map<String, Object> stage : stages) {
            emitToolCall(sink, runId, (String) stage.get("toolCallName"),
                    (Map<String, Object>) stage.get("metadata"));
        }
    }

    /** SQL 生成阶段 → TOOL_CALL 事件序列（ARGS 里放候选 S2SQL 片段、纠正/翻译结果等元数据） */
    private void emitSqlStageEvents(ChatParseResp parseResp, String runId, AgUiEventSink sink) {
        SemanticParseInfo top1 = parseResp.getSelectedParses().get(0);
        List<Map<String, Object>> stages = new ArrayList<>();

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

    /** 服务端执行 top-1 并按节点下发 A2UI（SQL 只在服务端；TOOL_CALL END 延迟到执行成功后） */
    private void executeAndRender(Long queryId, SemanticParseInfo parseInfo,
            List<SemanticParseInfo> candidates, ChatStreamReq streamReq, User user,
            AgUiEventSink sink, A2uiComposer composer, AtomicReference<Long> queryIdRef) {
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

        // 节点 3 骨架先出现（数据查询）；图表在 TOOL_CALL_RESULT 数据到达后绘制
        composer.emitResultNodeSkeleton(parseInfo, sink);

        long executeStart = System.nanoTime();
        Long chatId = streamReq.getChatId() == null ? 0L : streamReq.getChatId().longValue();
        QueryResult queryResult;
        try {
            queryResult = chatQueryService.execute(executeReq);
        } catch (Exception e) {
            // 执行异常：不发 TOOL_CALL_END；FAILED 终态与真实原因由 run() 的统一 catch 落库，
            // 数据库真实错误（如 ORA-32034）原文透传不被掩盖；会话树落 toolResult:error
            sessionTreeRecorder.onToolResult(chatId, runId, sqlExecuteToolCallId, "sql_execute",
                    "error", describeRootCause(e), (System.nanoTime() - executeStart) / 1_000_000L,
                    user);
            throw new RuntimeException(String.format("服务端执行失败：%s", describeRootCause(e)), e);
        }
        long queryCostMs = (System.nanoTime() - executeStart) / 1_000_000L;
        if (queryResult == null) {
            markRunFailed(queryId, "服务端执行 top-1 候选失败：无执行结果");
            sessionTreeRecorder.onToolResult(chatId, runId, sqlExecuteToolCallId, "sql_execute",
                    "error", "服务端执行 top-1 候选失败：无执行结果",
                    (System.nanoTime() - executeStart) / 1_000_000L, user);
            sink.send(runError(runId, "execute_failed", "服务端执行 top-1 候选失败：无执行结果"));
            return;
        }
        // 底层执行失败（JdbcExecutor 吞掉 SQL 异常放进 errorMsg 正常返回，如 ORA-00907）：
        // 数据查询节点渲染失败态与真实原因，不再按成功空结果渲染导致前端永远"数据查询中"
        if (isQueryFailed(queryResult)) {
            String message = describeQueryFailure(queryResult);
            composer.emitResultError(message, sink);
            markRunFailed(queryId, message);
            sink.send(runError(runId, "execute_failed", message));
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
        // 会话树：toolResult（成功，摘要 + 耗时，issue #75）
        sessionTreeRecorder.onToolResult(chatId, runId, sqlExecuteToolCallId, "sql_execute",
                "success", content, queryCostMs, user);

        // 数据落 dataModel：图表/表格在 TOOL_CALL_RESULT 后绘制（组件 @path 绑定原地刷新）
        composer.mergeResultData(queryResult, candidates, queryCostMs);
        composer.emitDataModel(sink);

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

        // 最终组件表：数据查询节点补耗时（组件 id 与 surfaceId 稳定，原地刷新）
        composer.emitFinalComponents(queryResult, sink);
    }

    /**
     * A2UI 分期编排器：按 v3 原型的三节点 workflow 布局逐节点下发官方 A2UI v1.0 消息。
     *
     * <p>
     * 组件树（组件 id 稳定，XID 字符）：
     * </p>
     * 
     * <pre>
     * root(Column)
     * ├─ intent_node_(qid)   WorkflowNode 意图解析（chips + 筛选 + 召回信息 Tab）
     * ├─ sql_node_(qid)      WorkflowNode SQL生成（默认折叠；Schema映射/Few-shot/LLM解析S2SQL/
     * │                      修正S2SQL/最终执行SQL 五 Tab；LLM解析S2SQL、导出日志按钮）
     * ├─ result_node_(qid)   WorkflowNode 数据查询（图表/表格 Switch 二选一，默认图表；
     * │                      单值结果只下发 MetricCard，无 chart/table 组件）
     * └─ selector_(qid)      CandidateSelector（多候选时）
     * </pre>
     *
     * <p>
     * 数据全部经 dataModel {@code @path} 绑定，为 #18 增量刷新预留。
     * </p>
     */
    class A2uiComposer {

        private final String surfaceId;
        private final Long queryId;
        private final Map<String, Object> dataModel;
        private final List<Map<String, Object>> components = new ArrayList<>();
        /** sink 为空（历史重建）时缓存消息，runId drain 后返回 */
        private final List<Map<String, Object>> bufferedMessages = new ArrayList<>();
        private final String runId;
        private boolean surfaceCreated;
        private boolean intentEmitted;
        private boolean sqlEmitted;
        private boolean resultEmitted;
        private boolean thinkingEmitted;

        A2uiComposer(Long queryId, Map<String, Object> baseDataModel, String runId) {
            this.queryId = queryId;
            this.runId = runId;
            this.surfaceId = "chat_" + queryId;
            this.dataModel = baseDataModel == null ? new LinkedHashMap<>() : baseDataModel;
        }

        // ---------- 节点 1：意图解析 ----------
        synchronized void emitIntentNode(SemanticParseInfo top1, Long costMs, AgUiEventSink sink) {
            if (intentEmitted) {
                return;
            }
            intentEmitted = true;
            if (top1 != null) {
                dataModel.put("parseInfo", buildParseInfoNode(
                        (Map<String, Object>) dataModel.get("parseInfo"), top1, null));
                mergeThinkingData(top1);
            }
            String bodyId = "intent_body_" + queryId;
            components.add(workflowNode("intent_node_" + queryId, "意图解析", "file-search", costMs,
                    false, false, null, bodyId,
                    parseError == null ? null : binding("/parseError")));
            // 筛选条件行：仅当解析确实带日期区间时才下发（无筛选不渲染整行，避免空筛选行常显）
            boolean hasDateFilter = dataModel.get("parseInfo") instanceof Map
                    && ((Map<?, ?>) dataModel.get("parseInfo")).get("dateInfo") != null;
            List<String> intentChildren =
                    new ArrayList<>(List.of("intent_summary_" + queryId, "intent_tabs_" + queryId));
            if (hasDateFilter) {
                intentChildren.add(1, "intent_filter_" + queryId);
            }
            components.add(column(bodyId, intentChildren));

            Map<String, Object> summary =
                    a2uiComponent("IntentSummary", "intent_summary_" + queryId);
            summary.put("dataSet", binding("/parseInfo/dataSet"));
            summary.put("queryMode", binding("/parseInfo/queryMode"));
            summary.put("metrics", binding("/parseInfo/metrics"));
            summary.put("dimensions", binding("/parseInfo/dimensions"));
            components.add(summary);

            if (hasDateFilter) {
                Map<String, Object> filter =
                        a2uiComponent("QueryFilterRow", "intent_filter_" + queryId);
                filter.put("queryText", binding("/queryText"));
                filter.put("dateInfo", binding("/parseInfo/dateInfo"));
                components.add(filter);
            }

            Map<String, Object> recall = a2uiComponent("RecallInfo", "recall_" + queryId);
            recall.put("queryId", queryId);
            recall.put("metrics", binding("/parseInfo/metrics"));
            recall.put("dimensions", binding("/parseInfo/dimensions"));
            components.add(recall);

            Map<String, Object> tabs = a2uiComponent("Tabs", "intent_tabs_" + queryId);
            tabs.put("tabs", List.of(tab("召回信息", "recall_" + queryId)));
            components.add(tabs);

            refreshRoot();
            emitComponents(sink);
        }

        // ---------- 错误态与思考过程 ----------

        /** 解析失败：意图解析节点显示真实原因，后续节点不再下发 */
        private String parseError;

        /**
         * 思考节点先于解析出现（item 37）：dataModel.thinking = {status:'thinking'}， 前端 ThinkingStreamContext
         * 的流式增量实时渲染；解析完成后由 mergeThinkingData/ mergeStreamingThinking 写入终态文本。
         */
        synchronized void emitThinkingNode(AgUiEventSink sink) {
            if (thinkingEmitted) {
                return;
            }
            thinkingEmitted = true;
            Map<String, Object> thinking = new LinkedHashMap<>();
            thinking.put("status", "thinking");
            dataModel.put("thinking", thinking);
            refreshRoot();
            emitComponents(sink);
        }

        /** 解析完成后并入 parseInfo（含耗时），供意图节点与思考终态 costMs 使用 */
        @SuppressWarnings("unchecked")
        synchronized void mergeParseMeta(ChatParseResp parseResp, SemanticParseInfo top1) {
            if (top1 == null) {
                return;
            }
            dataModel.put("parseInfo", buildParseInfoNode(
                    (Map<String, Object>) dataModel.get("parseInfo"), top1, parseResp));
        }

        /**
         * 流式思考文本（解析期间 TOOL_CALL_ARGS 增量累积）→ dataModel.thinking 终态； LLMResp.thought（终态解释）已写入时优先保留
         * thought。
         */
        @SuppressWarnings("unchecked")
        synchronized void mergeStreamingThinking(String streamedText) {
            if (StringUtils.isBlank(streamedText)) {
                return;
            }
            Object existing = dataModel.get("thinking");
            if (existing instanceof Map && StringUtils
                    .isNotBlank((String) ((Map<String, Object>) existing).get("text"))) {
                return;
            }
            Map<String, Object> thinking = new LinkedHashMap<>();
            thinking.put("status", "done");
            thinking.put("text", streamedText.trim());
            if (dataModel.get("parseInfo") instanceof Map) {
                Object cost = ((Map<String, Object>) dataModel.get("parseInfo")).get("parseCostMs");
                if (cost instanceof Number) {
                    thinking.put("costMs", ((Number) cost).longValue());
                }
            }
            dataModel.put("thinking", thinking);
        }

        /**
         * 思考终态收敛（item 37）：没有任何思考文本（规则路径/无 thought/无增量）时不下发思考节点， 避免前端出现误导性的「已完成（0 字）」空思考卡。
         */
        @SuppressWarnings("unchecked")
        synchronized void finalizeThinking() {
            Object thinking = dataModel.get("thinking");
            boolean hasText = thinking instanceof Map && StringUtils
                    .isNotBlank((String) ((Map<String, Object>) thinking).get("text"));
            if (hasText) {
                Object cost = dataModel.get("parseInfo") instanceof Map
                        ? ((Map<String, Object>) dataModel.get("parseInfo")).get("parseCostMs")
                        : null;
                if (cost instanceof Number
                        && !((Map<String, Object>) thinking).containsKey("costMs")) {
                    ((Map<String, Object>) thinking).put("costMs", ((Number) cost).longValue());
                }
                return;
            }
            dataModel.remove("thinking");
            components.removeIf(
                    component -> ("thinking_node_" + queryId).equals(component.get("id")));
        }

        synchronized void mergeParseError(String errorMessage) {
            dataModel.put("parseError", StringUtils.isBlank(errorMessage) ? "解析失败：未产生候选解析"
                    : String.format("解析失败：%s", errorMessage));
            parseError = "1";
        }

        /** 大模型推理文本（LLMResp.thought）→ dataModel.thinking，供顶部思考过程节点渲染 */
        @SuppressWarnings("unchecked")
        private void mergeThinkingData(SemanticParseInfo top1) {
            try {
                Object context =
                        top1.getProperties() == null ? null : top1.getProperties().get("CONTEXT");
                Map<String, Object> contextMap = asMap(context);
                Map<String, Object> llmResp =
                        contextMap == null ? null : asMap(contextMap.get("llmResp"));
                Object thought = llmResp == null ? null : llmResp.get("thought");
                if (thought instanceof String && StringUtils.isNotBlank((String) thought)) {
                    Map<String, Object> thinking = new LinkedHashMap<>();
                    thinking.put("status", "done");
                    thinking.put("text", thought);
                    if (dataModel.get("parseInfo") instanceof Map) {
                        Object cost = ((Map<String, Object>) dataModel.get("parseInfo"))
                                .get("parseCostMs");
                        if (cost instanceof Number) {
                            thinking.put("costMs", ((Number) cost).longValue());
                        }
                    }
                    dataModel.put("thinking", thinking);
                }
            } catch (Exception e) {
                log.debug("merge thinking data failed: {}", e.getMessage());
            }
        }

        /** 执行失败：数据查询节点显示红色错误 + 真实原因（前端提供「再试一次」，导出置灰） */
        synchronized void emitResultError(String errorMessage, AgUiEventSink sink) {
            finalizeThinking();
            dataModel.put("resultError", StringUtils.defaultIfBlank(errorMessage, "执行失败"));
            for (int i = 0; i < components.size(); i++) {
                Map<String, Object> component = components.get(i);
                if (("result_view_" + queryId).equals(component.get("id"))) {
                    Map<String, Object> updated = new LinkedHashMap<>(component);
                    updated.put("errorText", binding("/resultError"));
                    components.set(i, updated);
                } else if (("result_node_" + queryId).equals(component.get("id"))) {
                    Map<String, Object> updated = new LinkedHashMap<>(component);
                    updated.put("errorText", binding("/resultError"));
                    components.set(i, updated);
                }
            }
            if (!components.isEmpty()) {
                emitComponents(sink);
            }
        }

        // ---------- 节点 2：SQL 生成（默认折叠） ----------
        synchronized void emitSqlNode(SemanticParseInfo top1, Long costMs, AgUiEventSink sink) {
            if (sqlEmitted) {
                return;
            }
            sqlEmitted = true;
            if (top1 != null) {
                dataModel.put("parseInfo", buildParseInfoNode(
                        (Map<String, Object>) dataModel.get("parseInfo"), top1, null));
            }
            List<Map<String, Object>> actions = new ArrayList<>();
            // 卡片头部不再放「LLM解析S2SQL」入口：与下方同名 Tab 重复（只保留导出日志；收起由 collapsible 提供）
            actions.add(nodeAction("导出日志", "export_log"));

            String tabsId = "sql_tabs_" + queryId;
            components.add(workflowNode("sql_node_" + queryId, "SQL生成", "thunderbolt", costMs, true,
                    true, actions, tabsId));

            Map<String, Object> schemaMap = a2uiComponent("SchemaMap", "schema_map_" + queryId);
            schemaMap.put("rows", binding("/parseInfo/schemaMap"));
            components.add(schemaMap);

            Map<String, Object> fewshot = a2uiComponent("FewShotList", "fewshot_" + queryId);
            fewshot.put("examples", binding("/parseInfo/fewShots"));
            components.add(fewshot);

            Map<String, Object> parsedSql = a2uiComponent("SqlView", "parsed_sql_" + queryId);
            parsedSql.put("queryId", queryId);
            parsedSql.put("label", "LLM解析S2SQL");
            parsedSql.put("sql", binding("/parseInfo/parsedS2SQL"));
            components.add(parsedSql);

            Map<String, Object> correctedSql = a2uiComponent("SqlView", "corrected_sql_" + queryId);
            correctedSql.put("queryId", queryId);
            correctedSql.put("label", "修正S2SQL");
            correctedSql.put("sql", binding("/parseInfo/correctedS2SQL"));
            // 对齐上游：修正S2SQL 只展示/复制，不提供编辑与执行入口（无 editable）
            components.add(correctedSql);

            Map<String, Object> finalSql = a2uiComponent("SqlView", "final_sql_" + queryId);
            finalSql.put("queryId", queryId);
            finalSql.put("label", "最终执行SQL");
            finalSql.put("sql", binding("/parseInfo/finalSql"));
            components.add(finalSql);

            Map<String, Object> tabs = a2uiComponent("Tabs", tabsId);
            tabs.put("tabs",
                    List.of(tab("Schema映射", "schema_map_" + queryId),
                            tab("Few-shot示例", "fewshot_" + queryId),
                            tab("LLM解析S2SQL", "parsed_sql_" + queryId),
                            tab("修正S2SQL", "corrected_sql_" + queryId),
                            tab("最终执行SQL", "final_sql_" + queryId)));
            components.add(tabs);

            refreshRoot();
            emitComponents(sink);
        }

        // ---------- 节点 3：数据查询（骨架 → 数据到位后绘制） ----------
        synchronized void emitResultNodeSkeleton(SemanticParseInfo top1, AgUiEventSink sink) {
            if (resultEmitted) {
                return;
            }
            resultEmitted = true;
            boolean singleMetric = dataModel.get("metric") != null;
            // 图表/数据 Switch 在节点标题行右侧（原型 v6 ChartDataSwitch 对齐）；单值结果无 Switch
            Map<String, Object> viewSwitchProps = singleMetric ? null
                    : new LinkedHashMap<>(
                            Map.of("viewSwitch", true, "viewSwitchKey", String.valueOf(queryId)));
            String bodyId = singleMetric ? "metric_" + queryId : "result_view_" + queryId;
            Map<String, Object> resultNode = workflowNode("result_node_" + queryId, "数据查询",
                    "database", null, false, false, null, bodyId);
            if (viewSwitchProps != null) {
                resultNode.putAll(viewSwitchProps);
            }
            components.add(resultNode);
            if (singleMetric) {
                Map<String, Object> metric = a2uiComponent("MetricCard", "metric_" + queryId);
                metric.put("queryId", queryId);
                metric.put("title", binding("/metric/title"));
                metric.put("value", binding("/metric/value"));
                components.add(metric);
            } else {
                Map<String, Object> view = a2uiComponent("ResultView", "result_view_" + queryId);
                view.put("queryId", queryId);
                view.put("question", binding("/queryText"));
                view.put("chartType", binding("/chartType"));
                view.put("columns", binding("/columns"));
                view.put("rows", binding("/rows"));
                view.put("viewSwitchKey", String.valueOf(queryId));
                components.add(view);
            }
            refreshRoot();
            emitComponents(sink);
        }

        /** 执行结果并入 dataModel（rows/columns/chartType/metric/parseInfo.finalSql/耗时） */
        synchronized void mergeResultData(QueryResult queryResult,
                List<SemanticParseInfo> candidates, long queryCostMs) {
            dataModel.put("queryId", queryResult.getQueryId());
            dataModel.put("chartType", recommendChartType(queryResult));
            dataModel.put("columns", columnPayload(queryResult));
            dataModel.put("rows", queryResult.getQueryResults() == null ? new ArrayList<>()
                    : queryResult.getQueryResults());
            if (StringUtils.isNotBlank(queryResult.getTextSummary())) {
                dataModel.put("textSummary", queryResult.getTextSummary());
            }
            dataModel.put("queryCostMs", queryCostMs);
            int rows = rowCount(queryResult);
            // #71 口径：单指标「无维度列」才折叠成指标卡；带下钻维度时维度值是答案的一部分
            boolean singleMetric =
                    rows == 1 && isSingleMetric(queryResult) && !hasCategoryColumn(queryResult);
            if (singleMetric) {
                Map<String, Object> metric = new LinkedHashMap<>();
                metric.put("title", metricTitle(queryResult));
                metric.put("value", firstValue(queryResult));
                dataModel.put("metric", metric);
                swapToMetricCard();
            }
            Object parseInfo = dataModel.get("parseInfo");
            if (parseInfo instanceof Map) {
                ((Map<String, Object>) parseInfo).put("finalSql", queryResult.getQuerySql());
            } else {
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("finalSql", queryResult.getQuerySql());
                dataModel.put("parseInfo", node);
            }
            if (candidates != null && candidates.size() > 1) {
                List<Map<String, Object>> cands = new ArrayList<>();
                for (SemanticParseInfo info : candidates) {
                    Map<String, Object> cand = new LinkedHashMap<>();
                    cand.put("parseId", info.getId());
                    cand.put("s2sql",
                            info.getSqlInfo() == null ? null : info.getSqlInfo().getParsedS2SQL());
                    cand.put("dataSet",
                            info.getDataSet() == null ? null : info.getDataSet().getName());
                    cands.add(cand);
                }
                dataModel.put("candidates", cands);
            }
        }

        /** 纯文本结果：数据查询节点原位替换为标准 Text（markdown 绑定 /textSummary） */
        private void swapResultChildToText() {
            for (int i = 0; i < components.size(); i++) {
                Map<String, Object> component = components.get(i);
                if (("result_node_" + queryId).equals(component.get("id"))) {
                    Map<String, Object> updated = new LinkedHashMap<>(component);
                    updated.put("child", "text_" + queryId);
                    components.set(i, updated);
                }
            }
            components
                    .removeIf(component -> ("result_view_" + queryId).equals(component.get("id")));
            if (components.stream()
                    .noneMatch(component -> ("text_" + queryId).equals(component.get("id")))) {
                Map<String, Object> text = a2uiComponent("Text", "text_" + queryId);
                text.put("text", binding("/textSummary"));
                components.add(text);
            }
        }

        /** 单值结果：不下发 chart/table，数据查询节点只渲染指标卡（组件原位替换，id 稳定） */
        private void swapToMetricCard() {
            for (int i = 0; i < components.size(); i++) {
                Map<String, Object> component = components.get(i);
                if (("result_node_" + queryId).equals(component.get("id"))) {
                    Map<String, Object> updated = new LinkedHashMap<>(component);
                    updated.put("child", "metric_" + queryId);
                    // 单值结果无图表/数据 Switch：标题行 Switch 一并移除（原型 v6 对齐）
                    updated.remove("viewSwitch");
                    updated.remove("viewSwitchKey");
                    components.set(i, updated);
                }
            }
            components
                    .removeIf(component -> ("result_view_" + queryId).equals(component.get("id")));
            if (components.stream()
                    .noneMatch(component -> ("metric_" + queryId).equals(component.get("id")))) {
                Map<String, Object> metric = a2uiComponent("MetricCard", "metric_" + queryId);
                metric.put("queryId", queryId);
                metric.put("title", binding("/metric/title"));
                metric.put("value", binding("/metric/value"));
                components.add(metric);
            }
        }

        void emitDataModel(AgUiEventSink sink) {
            emitComponents(sink);
        }

        /** 终态组件表：思考终态收敛 + 数据查询节点补耗时后整体刷新（组件 id 不变） */
        synchronized void emitFinalComponents(QueryResult queryResult, AgUiEventSink sink) {
            finalizeThinking();
            Long cost = dataModel.get("queryCostMs") instanceof Number
                    ? ((Number) dataModel.get("queryCostMs")).longValue()
                    : null;
            for (int i = 0; i < components.size(); i++) {
                Map<String, Object> component = components.get(i);
                if (("result_node_" + queryId).equals(component.get("id"))) {
                    Map<String, Object> updated = new LinkedHashMap<>(component);
                    updated.put("costMs", cost);
                    components.set(i, updated);
                }
            }
            refreshRoot();
            emitComponents(sink);
        }

        /** root 重建：移除旧 root 后追加（组件表扁平、root 必填且唯一） */
        private void refreshRoot() {
            components.removeIf(component -> "root".equals(component.get("id")));
            components.add(rootComponent());
        }

        // ---------- 下发原语 ----------

        private synchronized void emitComponents(AgUiEventSink sink) {
            List<Map<String, Object>> batch = new ArrayList<>();
            if (!surfaceCreated) {
                surfaceCreated = true;
                Map<String, Object> createSurface = new LinkedHashMap<>();
                createSurface.put("surfaceId", surfaceId);
                createSurface.put("catalogId", A2UI_CATALOG_ID);
                createSurface.put("sendDataModel", false);
                batch.add(a2uiEnvelope("createSurface", createSurface));
            }
            Map<String, Object> updateDataModel = new LinkedHashMap<>();
            updateDataModel.put("surfaceId", surfaceId);
            updateDataModel.put("path", "/");
            updateDataModel.put("value", snapshotDataModel());
            batch.add(a2uiEnvelope("updateDataModel", updateDataModel));

            Map<String, Object> updateComponents = new LinkedHashMap<>();
            updateComponents.put("surfaceId", surfaceId);
            updateComponents.put("components", new ArrayList<>(components));
            batch.add(a2uiEnvelope("updateComponents", updateComponents));

            if (sink == null) {
                bufferedMessages.addAll(batch);
                return;
            }
            for (Map<String, Object> message : batch) {
                sink.send(a2uiMessage(runId, message));
            }
        }

        /** 历史重建：缓冲的全部 a2ui 消息（A2UI v1.0 官方信封） */
        synchronized List<Map<String, Object>> drainBufferedMessages() {
            return new ArrayList<>(bufferedMessages);
        }

        private Map<String, Object> snapshotDataModel() {
            return new LinkedHashMap<>(dataModel);
        }

        // ---------- 组件工厂 ----------
        private Map<String, Object> rootComponent() {
            List<String> children = new ArrayList<>();
            // 思考节点只在有思考数据时下发（item 37）：直播态思考中/终态有文本，规则路径不下发
            if (dataModel.get("thinking") != null) {
                children.add("thinking_node_" + queryId);
                if (components.stream().noneMatch(
                        component -> ("thinking_node_" + queryId).equals(component.get("id")))) {
                    Map<String, Object> thinking =
                            a2uiComponent("ThinkingProcess", "thinking_node_" + queryId);
                    thinking.put("status", binding("/thinking/status"));
                    thinking.put("text", binding("/thinking/text"));
                    thinking.put("costMs", binding("/thinking/costMs"));
                    components.add(thinking);
                }
            }
            if (intentEmitted) {
                children.add("intent_node_" + queryId);
            }
            if (sqlEmitted) {
                children.add("sql_node_" + queryId);
            }
            if (resultEmitted) {
                children.add("result_node_" + queryId);
            }
            if (dataModel.get("candidates") instanceof List
                    && ((List<?>) dataModel.get("candidates")).size() > 1) {
                children.add("selector_" + queryId);
                boolean hasSelector = components.stream()
                        .noneMatch(c -> ("selector_" + queryId).equals(c.get("id")));
                if (hasSelector) {
                    Map<String, Object> selector =
                            a2uiComponent("CandidateSelector", "selector_" + queryId);
                    selector.put("candidates", binding("/candidates"));
                    components.add(selector);
                }
            }
            Map<String, Object> root = a2uiComponent("Column", "root");
            root.put("children", children);
            return root;
        }

        private Map<String, Object> workflowNode(String id, String title, String icon, Long costMs,
                boolean collapsible, boolean defaultCollapsed, List<Map<String, Object>> actions,
                String childId) {
            return workflowNode(id, title, icon, costMs, collapsible, defaultCollapsed, actions,
                    childId, null);
        }

        private Map<String, Object> workflowNode(String id, String title, String icon, Long costMs,
                boolean collapsible, boolean defaultCollapsed, List<Map<String, Object>> actions,
                String childId, Object errorText) {
            Map<String, Object> node = a2uiComponent("WorkflowNode", id);
            node.put("title", title);
            node.put("icon", icon);
            if (costMs != null) {
                node.put("costMs", costMs);
            }
            if (collapsible) {
                node.put("collapsible", true);
                node.put("defaultCollapsed", defaultCollapsed);
            }
            if (actions != null && !actions.isEmpty()) {
                node.put("actions", actions);
            }
            if (errorText != null) {
                node.put("errorText", errorText);
            }
            node.put("child", childId);
            return node;
        }

        private Map<String, Object> column(String id, List<String> children) {
            Map<String, Object> column = a2uiComponent("Column", id);
            column.put("children", children);
            return column;
        }

        private Map<String, Object> nodeAction(String label, String action) {
            Map<String, Object> actionMap = new LinkedHashMap<>();
            actionMap.put("label", label);
            actionMap.put("action", action);
            return actionMap;
        }

        private Map<String, Object> tab(String title, String childId) {
            Map<String, Object> tab = new LinkedHashMap<>();
            tab.put("title", title);
            tab.put("child", childId);
            return tab;
        }

        private Map<String, Object> binding(String path) {
            return new LinkedHashMap<>(Map.of("@path", path));
        }
    }

    /**
     * parseInfo 节点：数据集/查询模式/指标/下钻维度/日期范围（意图解析首行 chips）、 Schema 映射行、Few-shot 示例、各阶段 SQL（供各节点
     * Tab @path 绑定）。
     */
    private Map<String, Object> buildParseInfoNode(Map<String, Object> existing,
            SemanticParseInfo top1, ChatParseResp parseResp) {
        Map<String, Object> parseInfo =
                existing == null ? new LinkedHashMap<>() : new LinkedHashMap<>(existing);
        if (top1 != null) {
            parseInfo.put("queryMode", top1.getQueryMode());
            if (top1.getDataSet() != null) {
                parseInfo.put("dataSet", top1.getDataSet().getName());
                parseInfo.put("dataSetId", top1.getDataSet().getId());
            }
            if (top1.getSqlInfo() != null) {
                parseInfo.put("parsedS2SQL", top1.getSqlInfo().getParsedS2SQL());
                parseInfo.put("correctedS2SQL", top1.getSqlInfo().getCorrectedS2SQL());
            }
            List<String> metrics = new ArrayList<>();
            List<String> dimensions = new ArrayList<>();
            List<Map<String, Object>> schemaMap = new ArrayList<>();
            if (top1.getDataSet() != null) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("type", "数据集");
                row.put("name", top1.getDataSet().getName());
                row.put("bizName", top1.getDataSet().getBizName());
                row.put("source", "语义层模型");
                schemaMap.add(row);
            }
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
                    } else {
                        continue;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("type", type.toUpperCase().contains("METRIC") ? "指标" : "维度");
                    row.put("name", name);
                    row.put("bizName", element.getBizName());
                    row.put("source",
                            top1.getDataSet() == null ? "语义层模型"
                                    : String.format("模型「%s」%s", top1.getDataSet().getName(),
                                            type.toUpperCase().contains("METRIC") ? "度量" : "维度"));
                    schemaMap.add(row);
                }
            }
            parseInfo.put("metrics", metrics);
            parseInfo.put("dimensions", dimensions);
            if (!schemaMap.isEmpty()) {
                parseInfo.put("schemaMap", schemaMap);
            }
            DateConf dateConf = top1.getDateInfo();
            if (dateConf != null) {
                Map<String, Object> dateInfo = new LinkedHashMap<>();
                if (StringUtils.isNotBlank(dateConf.getStartDate())) {
                    dateInfo.put("startDate", dateConf.getStartDate());
                }
                if (StringUtils.isNotBlank(dateConf.getEndDate())) {
                    dateInfo.put("endDate", dateConf.getEndDate());
                }
                if (!dateInfo.isEmpty()) {
                    parseInfo.put("dateInfo", dateInfo);
                }
            }
            List<Map<String, Object>> fewShots = extractFewShots(top1);
            if (!fewShots.isEmpty()) {
                parseInfo.put("fewShots", fewShots);
            }
            if (parseResp != null && parseResp.getParseTimeCost() != null) {
                ParseTimeCostResp cost = parseResp.getParseTimeCost();
                if (cost.getParseTime() > 0) {
                    parseInfo.put("parseCostMs", cost.getParseTime());
                }
                if (cost.getSqlTime() > 0) {
                    parseInfo.put("sqlCostMs", cost.getSqlTime());
                }
            }
        }
        return parseInfo;
    }

    /**
     * Few-shot 示例：优先取解析 properties.CONTEXT.llmResp.sqlRespMap 首个结果的 fewShots （与前端 SqlItem
     * 同源）；结构不存在时返回空列表（Tab 显示无示例）。
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractFewShots(SemanticParseInfo top1) {
        List<Map<String, Object>> result = new ArrayList<>();
        try {
            Object context =
                    top1.getProperties() == null ? null : top1.getProperties().get("CONTEXT");
            Map<String, Object> contextMap = asMap(context);
            if (contextMap == null) {
                return result;
            }
            Map<String, Object> llmResp = asMap(contextMap.get("llmResp"));
            Map<String, Object> sqlRespMap =
                    llmResp == null ? null : asMap(llmResp.get("sqlRespMap"));
            if (sqlRespMap == null || sqlRespMap.isEmpty()) {
                return result;
            }
            Object first = sqlRespMap.values().iterator().next();
            Map<String, Object> firstMap = asMap(first);
            Object fewShots = firstMap == null ? null : firstMap.get("fewShots");
            if (fewShots instanceof List) {
                for (Object item : (List<Object>) fewShots) {
                    Map<String, Object> itemMap = asMap(item);
                    if (itemMap == null) {
                        continue;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("question", String.valueOf(itemMap.getOrDefault("question", "")));
                    row.put("sql", String.valueOf(itemMap.getOrDefault("sql", "")));
                    result.add(row);
                }
            }
        } catch (Exception e) {
            log.debug("extract fewShots failed: {}", e.getMessage());
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        if (value instanceof Map) {
            return (Map<String, Object>) value;
        }
        if (value instanceof String && StringUtils.isNotBlank((String) value)) {
            try {
                Object parsed = objectMapper.readValue((String) value, Object.class);
                if (parsed instanceof Map) {
                    return (Map<String, Object>) parsed;
                }
            } catch (Exception e) {
                return null;
            }
        }
        // POJO（如解析内存态的 ParseResult/LLMResp）：经 Jackson 转换后取字段
        if (value != null) {
            try {
                Object converted = objectMapper.convertValue(value, Object.class);
                if (converted instanceof Map) {
                    return (Map<String, Object>) converted;
                }
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private Map<String, Object> a2uiEnvelope(String messageKey, Map<String, Object> payload) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("version", "1.0");
        message.put(messageKey, payload);
        return message;
    }

    private Map<String, Object> a2uiComponent(String componentType, String id) {
        Map<String, Object> component = new LinkedHashMap<>();
        component.put("id", id);
        component.put("component", componentType);
        return component;
    }

    private boolean isSingleMetric(QueryResult queryResult) {
        if (queryResult.getQueryColumns() == null || rowCount(queryResult) != 1) {
            return false;
        }
        // 1 行 × 1 指标、无维度列（如 COUNT 总数）：也按单值结果处理
        if (queryResult.getQueryColumns().size() == 1) {
            return isNumericType(queryResult.getQueryColumns().get(0).getType());
        }
        if (queryResult.getQueryColumns().size() != 2) {
            return false;
        }
        return isNumericType(queryResult.getQueryColumns().get(1).getType());
    }

    /** 是否含维度/类目列：带维度列的结果必须走表格形态把维度值渲染进 DOM */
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
        boolean hasCategoryMark = columns.stream().anyMatch(
                column -> column != null && "CATEGORY".equalsIgnoreCase(column.getShowType()));
        boolean hasNumericColumn = columns.stream().anyMatch(column -> column != null
                && StringUtils.isNotBlank(column.getType()) && isNumericType(column.getType()));
        return hasCategoryMark && hasNumericColumn && columns.size() > 1;
    }

    private boolean isNumericType(String type) {
        String value = StringUtils.defaultString(type).toLowerCase();
        return value.contains("number") || value.contains("int") || value.contains("decimal")
                || value.contains("double") || value.contains("float") || value.contains("long");
    }

    private String metricTitle(QueryResult queryResult) {
        if (queryResult.getQueryColumns().size() == 1) {
            return queryResult.getQueryColumns().get(0).getName();
        }
        return queryResult.getQueryColumns().get(1).getName();
    }

    private Object firstValue(QueryResult queryResult) {
        Map<String, Object> row = queryResult.getQueryResults().get(0);
        int columnIndex = queryResult.getQueryColumns().size() == 1 ? 0 : 1;
        String bizName = queryResult.getQueryColumns().get(columnIndex).getBizName();
        if (row.containsKey(bizName)) {
            return row.get(bizName);
        }
        return row.size() == 1 ? row.values().iterator().next()
                : row.values().stream().skip(columnIndex).findFirst().orElse(null);
    }

    /** 推荐图表类型：时间维度序列 → line；单指标聚合 → bar；指标维度均匀 → bar；少类别 → pie */
    private String recommendChartType(QueryResult queryResult) {
        if (queryResult.getQueryColumns() == null || queryResult.getQueryColumns().isEmpty()) {
            return "table";
        }
        // 首列为日期维度且多行：按天趋势 → 折线图（对齐 v3 原型场景 C）
        QueryColumn first = queryResult.getQueryColumns().get(0);
        String firstType = StringUtils.defaultString(first.getType()).toLowerCase();
        String firstShowType = StringUtils.defaultString(first.getShowType()).toLowerCase();
        boolean firstIsDate = firstShowType.contains("date") || firstType.contains("date")
                || isDateValues(queryResult);
        if (rowCount(queryResult) > 1 && firstIsDate) {
            return "line";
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

    /** 首列取值全为 yyyy-MM-dd（类型标记缺失时兜底）：按时间维度序列处理 */
    private boolean isDateValues(QueryResult queryResult) {
        if (queryResult.getQueryResults() == null || queryResult.getQueryResults().isEmpty()) {
            return false;
        }
        String bizName = queryResult.getQueryColumns().get(0).getBizName();
        for (Map<String, Object> row : queryResult.getQueryResults()) {
            Object value = row == null ? null : row.get(bizName);
            if (value == null || !String.valueOf(value).matches("20\\d{2}-\\d{2}-\\d{2}.*")) {
                return false;
            }
        }
        return true;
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

    private Long parseCostMsOf(ChatParseResp parseResp) {
        ParseTimeCostResp cost = parseResp == null ? null : parseResp.getParseTimeCost();
        return cost != null && cost.getParseTime() > 0 ? cost.getParseTime() : null;
    }

    /**
     * 历史重建：由已持久化的 QueryResult + 候选解析，确定性重建与直播 run 完全一致的 v3 workflow 三节点 A2UI v1.0 消息序列（同 surfaceId
     * chat_<queryId> / 组件 id / dataModel）。
     */
    @Override
    public List<Map<String, Object>> rebuildA2uiMessages(QueryResult queryResult,
            List<SemanticParseInfo> candidates) {
        List<Map<String, Object>> messages = new ArrayList<>();
        if (queryResult == null || queryResult.getQueryId() == null) {
            return messages;
        }
        try {
            SemanticParseInfo top1 =
                    candidates == null || candidates.isEmpty() ? null : candidates.get(0);
            A2uiComposer composer = new A2uiComposer(queryResult.getQueryId(),
                    buildRebuildDataModel(queryResult, candidates, top1), "history-rebuild");
            composer.emitIntentNode(top1, null, null);
            composer.emitSqlNode(top1, null, null);
            composer.emitResultNodeSkeleton(top1, null);
            composer.mergeResultData(queryResult, candidates, queryCostOf(queryResult));
            composer.emitDataModel(null);
            composer.emitFinalComponents(queryResult, null);
            messages.addAll(composer.drainBufferedMessages());
        } catch (Exception e) {
            log.warn("rebuild a2ui messages failed, queryId:{}", queryResult.getQueryId(), e);
        }
        return messages;
    }

    /** 历史重建数据模型：rows/columns/parseInfo/thinking/候选（与直播 run 同构） */
    private Map<String, Object> buildRebuildDataModel(QueryResult queryResult,
            List<SemanticParseInfo> candidates, SemanticParseInfo top1) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("queryId", queryResult.getQueryId());
        if (top1 != null) {
            model.put("parseInfo", buildParseInfoNode(null, top1, null));
            if (candidates != null && candidates.size() > 1) {
                List<Map<String, Object>> cands = new ArrayList<>();
                for (SemanticParseInfo info : candidates) {
                    Map<String, Object> cand = new LinkedHashMap<>();
                    cand.put("parseId", info.getId());
                    cand.put("s2sql",
                            info.getSqlInfo() == null ? null : info.getSqlInfo().getParsedS2SQL());
                    cand.put("dataSet",
                            info.getDataSet() == null ? null : info.getDataSet().getName());
                    cands.add(cand);
                }
                model.put("candidates", cands);
            }
        }
        if (StringUtils.isNotBlank(queryResult.getQuerySql())) {
            Object parseInfo = model.get("parseInfo");
            if (parseInfo instanceof Map) {
                ((Map<String, Object>) parseInfo).put("finalSql", queryResult.getQuerySql());
            } else {
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("finalSql", queryResult.getQuerySql());
                model.put("parseInfo", node);
            }
        }
        return model;
    }

    /** 历史重建时的数据查询耗时（QueryResult.queryTimeCost，缺省 0 时不展示） */
    private long queryCostOf(QueryResult queryResult) {
        return queryResult.getQueryTimeCost() != null ? queryResult.getQueryTimeCost() : 0L;
    }

    /** sql_execute 的 TOOL_CALL START/ARGS：END 延迟到执行成功后发（异常时不能照常 END） */
    private String emitExecuteToolCallStart(AgUiEventSink sink, Map<String, Object> metadata) {
        String toolCallId = "sql_execute-" + UUID.randomUUID();
        sink.send(new ToolCallStartEvent(toolCallId, "sql_execute"));
        sink.send(new ToolCallArgsEvent(toolCallId, toJson(metadata)));
        return toolCallId;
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

    /**
     * system-reminder 文本（动态召回内嵌最新 user 消息，前端只渲染问题块，issue #75）： 召回摘要（指标/维度/数据集）+ 解析日期。内容只作持久层存储与提示词
     * reminder 化，不动历史前缀。
     */
    private String buildSystemReminder(SemanticParseInfo top1) {
        try {
            List<String> metrics = new ArrayList<>();
            List<String> dimensions = new ArrayList<>();
            if (top1.getElementMatches() != null) {
                for (SchemaElementMatch match : top1.getElementMatches()) {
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
            StringBuilder reminder = new StringBuilder();
            reminder.append(ChatNodeTypes.SYSTEM_REMARKER_OPEN).append("\n召回: ");
            if (top1.getDataSet() != null) {
                reminder.append("数据集[").append(top1.getDataSet().getName()).append("] ");
            }
            if (!metrics.isEmpty()) {
                reminder.append("指标[").append(String.join(",", metrics)).append("] ");
            }
            if (!dimensions.isEmpty()) {
                reminder.append("维度[").append(String.join(",", dimensions)).append("]");
            }
            reminder.append("\n查询模式: ").append(StringUtils.defaultString(top1.getQueryMode()));
            if (top1.getDateInfo() != null
                    && StringUtils.isNotBlank(top1.getDateInfo().getStartDate())) {
                reminder.append("\n解析日期: ").append(top1.getDateInfo().getStartDate());
                if (StringUtils.isNotBlank(top1.getDateInfo().getEndDate())) {
                    reminder.append(" ~ ").append(top1.getDateInfo().getEndDate());
                }
            }
            reminder.append("\n").append(ChatNodeTypes.SYSTEM_REMARKER_CLOSE);
            return reminder.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private String errorCodeOf(Event event) {
        return event instanceof RunErrorEvent runError ? runError.code() : null;
    }

    private String errorMessageOf(Event event) {
        return event instanceof RunErrorEvent runError ? runError.message() : null;
    }
}
