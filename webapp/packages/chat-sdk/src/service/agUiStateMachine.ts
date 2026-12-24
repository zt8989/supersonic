/**
 * AG-UI 事件状态机（纯函数）：把事件流归约为渲染与回退所需的运行状态。
 * 阶段进度 → 候选展示（STATE_SNAPSHOT）→ 最终 SQL/执行状态（STATE_DELTA）→
 * 执行结果（TOOL_CALL_RESULT）→ A2UI 组件目录（CUSTOM a2ui）→ 完成/错误。
 */
import type { AgUiEvent, AgUiStage } from './agUiStream';

/** A2UI 受限组件目录 */
export type A2uiComponentType =
  | 'chart'
  | 'table'
  | 'text'
  | 'markdown'
  | 'metric_card'
  | 'candidate_selector';

export interface A2uiComponent {
  type: A2uiComponentType;
  id: string;
  surfaceId?: string;
  queryId?: number;
  chartType?: string;
  content?: string;
  title?: string;
  value?: any;
  columns?: { name?: string; type?: string; bizName?: string }[];
  data?: Record<string, any>[];
  candidates?: { parseId?: number; s2sql?: string; dataSet?: string }[];
  [key: string]: any;
}

export interface AgUiCandidate {
  parseId?: number;
  s2sql?: string;
  dataSet?: string;
  dataSetId?: number;
  queryMode?: string;
  confidence?: number;
}

export interface AgUiRunState {
  runId?: string;
  threadId?: number;
  started: boolean;
  finished: boolean;
  error?: { code?: string; message?: string };
  /** 最近一次 TOOL_CALL_START 的阶段 */
  stage?: AgUiStage;
  /** 已完成阶段（TOOL_CALL_END 到达后记录） */
  completedStages: AgUiStage[];
  snapshot?: {
    queryId?: number;
    candidates: AgUiCandidate[];
  };
  finalSql?: string;
  queryId?: number;
  executeState?: string;
  textSummary?: string;
  /** TOOL_CALL_RESULT 载荷（queryId、行数、列结构） */
  toolResult?: { queryId?: number; rowCount?: number; columns?: any[] };
  /** 顺序收到的 A2UI 组件目录 */
  components: A2uiComponent[];
}

export function initialAgUiState(): AgUiRunState {
  return { started: false, finished: false, completedStages: [], components: [] };
}

export function applyAgUiEvent(state: AgUiRunState, event: AgUiEvent): AgUiRunState {
  const next: AgUiRunState = { ...state, components: state.components };
  switch (event.type) {
    case 'RUN_STARTED':
      next.started = true;
      next.runId = event.runId;
      next.threadId = event.threadId;
      break;
    case 'RUN_FINISHED':
      next.finished = true;
      break;
    case 'RUN_ERROR':
      next.error = { code: event.code, message: event.message };
      break;
    case 'TOOL_CALL_START':
      next.stage = event.toolCallName as AgUiStage;
      break;
    case 'TOOL_CALL_END':
      if (event.toolCallName || state.stage) {
        const stage = (event.toolCallName || state.stage) as AgUiStage;
        if (!next.completedStages.includes(stage)) {
          next.completedStages = [...next.completedStages, stage];
        }
      }
      break;
    case 'STATE_SNAPSHOT':
      next.snapshot = {
        queryId: event.snapshot?.queryId,
        candidates: event.snapshot?.candidates || [],
      };
      if (event.snapshot?.queryId != null) {
        next.queryId = event.snapshot.queryId;
      }
      break;
    case 'STATE_DELTA':
      for (const op of event.deltaOps || []) {
        applyPatch(next, op);
      }
      break;
    case 'TOOL_CALL_RESULT':
      next.toolResult = event.content;
      break;
    case 'CUSTOM':
      if (event.name === 'a2ui' && event.value) {
        const component = event.value.component;
        if (component?.type) {
          next.components = [...next.components, component as A2uiComponent];
        }
      }
      break;
    default:
      break;
  }
  return next;
}

/** JSON Patch（仅 add/replace）落到运行状态的扁平字段 */
function applyPatch(state: AgUiRunState, op: { op: string; path: string; value: any }) {
  if (op.op !== 'add' && op.op !== 'replace') {
    return;
  }
  const path = op.path.replace(/^\//, '');
  if (path === 'finalSql') {
    state.finalSql = op.value;
  } else if (path === 'queryId') {
    state.queryId = op.value;
  } else if (path === 'executeState') {
    state.executeState = op.value;
  } else if (path === 'textSummary') {
    state.textSummary = op.value;
  }
}

/** 事件流是否成功走到 RUN_FINISHED */
export function isRunSuccessful(state: AgUiRunState): boolean {
  return state.finished && !state.error;
}
