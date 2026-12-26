/**
 * AG-UI 全链路问答（前端接入层）：调 runAgUiChat（官方 @ag-ui/client HttpAgent）消费事件流 +
 * 薄状态机归约，把结果转成 chat-sdk 现有渲染路径可用的结构（候选 parseInfos + MsgDataType），
 * 同时保留 A2UI v1.0 官方消息供 @a2ui/react 渲染。
 *
 * 失败语义（沿用 runAgUiChat）：
 * - isAgUiUnavailable / isAgUiRunError → 上层回退 REST；
 * - isAgUiIdleTimeout → 真实失败，不回退。
 */
import { runAgUiChat, AG_UI_STREAM_IDLE_TIMEOUT_MS, type AgUiStage } from './agUiStream';
import {
  applyAgUiEvent,
  initialAgUiState,
  isRunSuccessful,
  extractDataModel,
  type AgUiRunState,
  type A2uiMessage,
} from './agUiStateMachine';

export interface AgUiChatArgs {
  queryText?: string;
  chatId?: number;
  agentId?: number;
  dataSetId?: number;
  queryFilters?: any;
  /** 切换候选 run：只带 parseId */
  queryId?: number;
  parseId?: number;
  /** 重新查询 run：覆盖解析的日期范围 */
  dateInfo?: any;
  /** 重新查询 run：覆盖解析的维度筛选 */
  dimensionFilters?: any[];
  /** 重新查询 run：修正 S2SQL 重新执行（服务端重查已落库解析） */
  editedStatement?: string;
}

export interface AgUiChatResult {
  state: AgUiRunState;
  /** 候选解析（与 REST /parse 的 selectedParses 同构的最小集） */
  parseInfos: any[];
  /** 可直接交给 ChatMsg/ExecuteItem 渲染的 MsgDataType */
  data: any | undefined;
  /** A2UI v1.0 官方消息序列（交 A2uiRenderer / @a2ui/react 渲染） */
  a2uiMessages: A2uiMessage[];
}

/** 流式过程中的增量快照（逐节点渲染用） */
export interface AgUiProgress {
  state: AgUiRunState;
  a2uiMessages: A2uiMessage[];
  finished: boolean;
  error?: { code?: string; message?: string };
}

export async function chatQueryViaAgUiStream(
  args: AgUiChatArgs,
  onStageChange?: (stage: string) => void,
  idleTimeoutMs: number = AG_UI_STREAM_IDLE_TIMEOUT_MS,
  onProgress?: (progress: AgUiProgress) => void
): Promise<AgUiChatResult> {
  let state = initialAgUiState();
  await runAgUiChat(
    args,
    {
      onEvent: event => {
        state = applyAgUiEvent(state, event);
        // 逐节点逐行出现：事件到达即上抛增量快照（TOOL_CALL → 节点出现；
        // CUSTOM a2ui → surface 内容；TOOL_CALL_RESULT → 图表数据）
        onProgress?.({
          state,
          a2uiMessages: state.a2uiMessages,
          finished: state.finished,
          error: state.error,
        });
      },
      onStageChange,
    },
    idleTimeoutMs
  );

  if (!isRunSuccessful(state)) {
    throw Object.assign(new Error(state.error?.message || 'ag-ui run failed'), {
      isAgUiRunError: true,
      agUiErrorCode: state.error?.code,
    });
  }

  return {
    state,
    parseInfos: buildParseInfos(state),
    data: buildMsgData(state),
    a2uiMessages: state.a2uiMessages,
  };
}

/** STATE_SNAPSHOT 候选 → 与 REST selectedParses 兼容的最小 parseInfo 集合 */
function buildParseInfos(state: AgUiRunState): any[] {
  return (state.snapshot?.candidates || []).map(candidate => ({
    id: candidate.parseId,
    queryId: state.snapshot?.queryId,
    queryMode: candidate.queryMode,
    score: candidate.confidence,
    dataSet: candidate.dataSet ? { name: candidate.dataSet, id: candidate.dataSetId } : undefined,
    sqlInfo: candidate.s2sql ? { parsedS2SQL: candidate.s2sql } : undefined,
    dimensionFilters: [],
  }));
}

function isDateColumn(column: { bizName?: string }, rows: Record<string, any>[]): boolean {
  const key = column.bizName;
  if (!key || rows.length === 0) {
    return false;
  }
  return rows.every(row => /^\d{4}-\d{2}-\d{2}/.test(String(row[key] ?? '')));
}

/** A2UI dataModel（rows/columns/chartType/textSummary/metric）→ MsgDataType（ChatMsg 可渲染） */
function buildMsgData(state: AgUiRunState): any | undefined {
  const queryId = state.queryId ?? state.snapshot?.queryId;
  const dataModel = extractDataModel(state.a2uiMessages) || {};
  const columns = (dataModel.columns || []) as any[];
  const rows = (dataModel.rows || []) as Record<string, any>[];
  const chartType = dataModel.chartType as string | undefined;
  const hasRows = rows.length > 0 && columns.length > 0;

  if (!hasRows) {
    if (dataModel.textSummary || state.textSummary) {
      return {
        queryId,
        queryState: 'SUCCESS',
        queryMode: 'PLAIN_TEXT',
        textSummary: dataModel.textSummary || state.textSummary,
      };
    }
    return undefined;
  }
  // 与 REST execute 返回的 queryColumns 同构：沿用后端 showType，仅补 authorized；
  // 首列取值全为 yyyy-MM-dd 日期时标 DATE（覆盖后端 CATEGORY），让 ChatMsg 走 MetricTrend（折线图）分支
  const firstColumnIsDate =
    rows.length > 0 && columns.length > 0 && isDateColumn(columns[0], rows);
  const typedColumns = columns.map((column, index) => ({
    ...column,
    ...(index === 0 && firstColumnIsDate ? { showType: 'DATE' } : {}),
    authorized: true,
  }));
  return {
    queryId,
    queryState: 'SUCCESS',
    queryMode: 'METRIC',
    queryColumns: typedColumns,
    queryResults: rows,
    chatContext: { id: queryId },
    textSummary: dataModel.textSummary || state.textSummary,
    metricCard: dataModel.metric
      ? { title: dataModel.metric.title, value: dataModel.metric.value }
      : undefined,
    // 首次渲染（chartType 缺省时 ChatMsg 默认图表形态）由 a2ui 数据模型驱动
    recommendedChartType: chartType,
  };
}

export type { AgUiStage };
