/**
 * AG-UI 事件状态机（纯函数，薄适配层）：把官方 @ag-ui/client 校验后的事件归约为
 * 渲染与回退所需的运行状态。协议与事件类型来自官方 SDK，这里只做归约。
 * 阶段进度 → 候选展示（STATE_SNAPSHOT）→ 最终 SQL/执行状态（STATE_DELTA）→
 * 执行结果（TOOL_CALL_RESULT）→ A2UI v1.0 渲染消息（CUSTOM a2ui）→ 完成/错误。
 */
import type { AgUiStage } from './agUiStream';

/** A2UI v1.0 官方消息（createSurface / updateComponents / updateDataModel / deleteSurface） */
export interface A2uiMessage {
  version?: string;
  createSurface?: Record<string, any>;
  updateComponents?: Record<string, any>;
  updateDataModel?: Record<string, any>;
  deleteSurface?: Record<string, any>;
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

/** 事件信封（与 @ag-ui/core 事件字段的宽松视图） */
export interface AgUiEvent {
  type: string;
  runId?: string;
  threadId?: string | number;
  toolCallId?: string;
  toolCallName?: string;
  delta?: any;
  snapshot?: Record<string, any>;
  content?: string | Record<string, any>;
  name?: string;
  value?: Record<string, any>;
  code?: string;
  message?: string;
  [key: string]: any;
}

export interface AgUiRunState {
  runId?: string;
  threadId?: string;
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
  /** TOOL_CALL_RESULT 载荷（content 为 JSON 字符串或对象） */
  toolResult?: Record<string, any>;
  /** 顺序收到的 A2UI v1.0 官方消息（CUSTOM a2ui 的 value） */
  a2uiMessages: A2uiMessage[];
  /** 思考过程流式文本：TOOL_CALL_ARGS 增量累积（顶部思考过程节点逐字展示） */
  thinkingText: string;
  /** 思考专用 TOOL_CALL（toolCallName=thinking）的 toolCallId：只累积该工具的 delta */
  thinkingToolCallId?: string;
  /** 思考/解析进行中（RUN 未结束且无错误） */
  thinkingActive: boolean;
}

export function initialAgUiState(): AgUiRunState {
  return {
    started: false,
    finished: false,
    completedStages: [],
    a2uiMessages: [],
    thinkingText: '',
    thinkingActive: true,
  };
}

export function applyAgUiEvent(state: AgUiRunState, event: AgUiEvent): AgUiRunState {
  const next: AgUiRunState = { ...state, a2uiMessages: state.a2uiMessages };
  switch (event.type) {
    case 'RUN_STARTED':
      next.started = true;
      next.runId = event.runId;
      next.threadId = event.threadId as string | undefined;
      break;
    case 'RUN_FINISHED':
      next.finished = true;
      next.thinkingActive = false;
      break;
    case 'RUN_ERROR':
      next.error = { code: event.code, message: event.message };
      next.thinkingActive = false;
      break;
    case 'TOOL_CALL_START':
      next.stage = event.toolCallName as AgUiStage;
      // 思考专用 TOOL_CALL：记录 toolCallId，后续只有它的 ARGS delta 才累积为思考文本
      if (event.toolCallName === 'thinking' && event.toolCallId) {
        next.thinkingToolCallId = event.toolCallId;
      }
      break;
    case 'TOOL_CALL_ARGS': {
      // 思考过程流式文本：仅累积 thinking 工具的正文增量原文（截断防爆内存）；
      // 阶段元数据（schema_mapping/sql_generate 等整包 JSON ARGS）不混入思考文本
      const delta = typeof event.delta === 'string' ? event.delta : '';
      if (delta && state.thinkingToolCallId && event.toolCallId === state.thinkingToolCallId) {
        next.thinkingText = (state.thinkingText + delta).slice(0, 8000);
      }
      break;
    }
    case 'TOOL_CALL_END':
      if (event.toolCallName || state.stage) {
        const stage = (event.toolCallName || state.stage) as AgUiStage;
        // thinking 是贯穿解析全程的流式通道，不算已完成阶段
        if (stage !== 'thinking' && !next.completedStages.includes(stage)) {
          next.completedStages = [...next.completedStages, stage];
        }
      }
      break;
    case 'STATE_SNAPSHOT':
      next.snapshot = {
        queryId: (event.snapshot as any)?.queryId,
        candidates: (event.snapshot as any)?.candidates || [],
      };
      if ((event.snapshot as any)?.queryId != null) {
        next.queryId = (event.snapshot as any).queryId;
      }
      break;
    case 'STATE_DELTA':
      for (const op of event.delta || []) {
        applyPatch(next, op);
      }
      break;
    case 'TOOL_CALL_RESULT': {
      const raw = event.content;
      if (typeof raw === 'string') {
        try {
          next.toolResult = JSON.parse(raw);
        } catch {
          next.toolResult = undefined;
        }
      } else {
        next.toolResult = raw as Record<string, any>;
      }
      break;
    }
    case 'CUSTOM':
      if (event.name === 'a2ui' && event.value) {
        next.a2uiMessages = [...next.a2uiMessages, event.value as A2uiMessage];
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

/** 从 A2UI 消息序列提取 surface dataModel（updateDataModel / createSurface 内联） */
export function extractDataModel(messages: A2uiMessage[]): Record<string, any> | undefined {
  let model: Record<string, any> | undefined;
  for (const message of messages) {
    if (message.updateDataModel?.value != null) {
      const path: string = message.updateDataModel.path || '/';
      const value = message.updateDataModel.value;
      if (path === '/') {
        model = value;
      } else {
        model = { ...(model || {}) };
        const keys = path.split('/').filter(Boolean);
        let cursor: any = model;
        keys.forEach((key, index) => {
          if (index === keys.length - 1) {
            cursor[key] = value;
          } else {
            cursor[key] = cursor[key] || {};
            cursor = cursor[key];
          }
        });
      }
    }
    if (message.createSurface?.dataModel) {
      model = { ...(model || {}), ...message.createSurface.dataModel };
    }
  }
  return model;
}
