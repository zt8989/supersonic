/**
 * AG-UI 全链路问答（前端接入层）：调 runAgUiChat 消费事件流 + 状态机，
 * 把结果归约为 chat-sdk 现有渲染路径可用的结构（候选 parseInfos + MsgDataType），
 * 同时保留 A2UI 组件目录供 A2uiRenderer 渲染。
 *
 * 失败语义（沿用 runAgUiChat）：
 * - isAgUiUnavailable / isAgUiRunError → 上层回退 REST；
 * - isAgUiIdleTimeout → 真实失败，不回退。
 */
import { runAgUiChat, AG_UI_STREAM_IDLE_TIMEOUT_MS, type AgUiEvent } from './agUiStream';
import {
  applyAgUiEvent,
  initialAgUiState,
  isRunSuccessful,
  type AgUiRunState,
  type A2uiComponent,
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
}

export interface AgUiChatResult {
  state: AgUiRunState;
  /** 候选解析（与 REST /parse 的 selectedParses 同构的最小集） */
  parseInfos: any[];
  /** 可直接交给 ChatMsg/ExecuteItem 渲染的 MsgDataType */
  data: any | undefined;
  components: A2uiComponent[];
}

export async function chatQueryViaAgUiStream(
  args: AgUiChatArgs,
  onStageChange?: (stage: string) => void,
  idleTimeoutMs: number = AG_UI_STREAM_IDLE_TIMEOUT_MS
): Promise<AgUiChatResult> {
  const events: AgUiEvent[] = [];
  let state = initialAgUiState();
  await runAgUiChat(
    args,
    {
      onEvent: event => {
        events.push(event);
        state = applyAgUiEvent(state, event);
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
    components: state.components,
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

/** a2ui chart/table/metric_card/markdown 组件 → MsgDataType（ChatMsg 可渲染） */
function buildMsgData(state: AgUiRunState): any | undefined {
  const queryId = state.queryId ?? state.snapshot?.queryId;
  const chart = state.components.find(c => c.type === 'chart');
  const table = state.components.find(c => c.type === 'table');
  const metricCard = state.components.find(c => c.type === 'metric_card');
  const markdown = state.components.find(c => c.type === 'markdown');
  const source = chart || table;
  if (!source) {
    if (markdown || metricCard) {
      return {
        queryId,
        queryState: 'SUCCESS',
        queryMode: 'PLAIN_TEXT',
        textSummary: markdown?.content,
      };
    }
    return undefined;
  }
  const columns = (source.columns || []).map((column, index) => ({
    ...column,
    // chart 组件需要 showType：首列类别、其余数值；首列全为 yyyy-MM-dd 日期时标 DATE，
    // 让 ChatMsg 走 MetricTrend（折线图）分支
    showType: chart
      ? index === 0
        ? isDateColumn(column, source.data || [])
          ? 'DATE'
          : 'CATEGORY'
        : 'NUMBER'
      : undefined,
    authorized: true,
  }));
  return {
    queryId,
    queryState: 'SUCCESS',
    queryMode: 'METRIC',
    queryColumns: columns,
    queryResults: source.data || [],
    chatContext: { id: queryId },
    textSummary: state.textSummary,
    metricCard: metricCard
      ? { title: metricCard.title, value: metricCard.value }
      : undefined,
  };
}
