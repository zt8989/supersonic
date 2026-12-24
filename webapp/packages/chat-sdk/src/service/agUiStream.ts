/**
 * AG-UI SSE 客户端（POST /api/chat/query/stream，text/event-stream）。
 *
 * 事件信封：{type, runId, timestamp, schemaVersion, ...载荷}；SSE `event:` 为事件类型，
 * `data:` 为 JSON。前端只发问句与上下文，SQL 永远不经过前端；服务端自动执行 top-1 候选。
 *
 * 空闲超时：任何字节到达（含 keep-alive 注释行）都重置空闲倒计时（默认 30s，可配）；
 * 超时主动 abort 并 reject（isAgUiIdleTimeout）。流不可用（HTTP 错误/环境不支持）或
 * RUN_ERROR 事件时 reject（isAgUiUnavailable / isAgUiRunError），由上层回退 REST。
 */
import { getToken, isMobile } from '../utils/utils';

export const AG_UI_STREAM_IDLE_TIMEOUT_MS = 30000;

export type AgUiEventType =
  | 'RUN_STARTED'
  | 'RUN_FINISHED'
  | 'RUN_ERROR'
  | 'TOOL_CALL_START'
  | 'TOOL_CALL_ARGS'
  | 'TOOL_CALL_END'
  | 'STATE_SNAPSHOT'
  | 'STATE_DELTA'
  | 'TOOL_CALL_RESULT'
  | 'CUSTOM'
  | 'TEXT_MESSAGE_START'
  | 'TEXT_MESSAGE_CONTENT'
  | 'TEXT_MESSAGE_END';

/** 服务端编排的阶段名（TOOL_CALL 的 toolCallName） */
export type AgUiStage =
  | 'schema_mapping'
  | 'intent_parse'
  | 'sql_generate'
  | 'sql_correct'
  | 'sql_translate'
  | 'sql_execute';

export interface AgUiEvent {
  type: AgUiEventType;
  runId?: string;
  timestamp?: number;
  schemaVersion?: string;
  threadId?: number;
  toolCallId?: string;
  toolCallName?: string;
  delta?: string;
  metadata?: Record<string, any>;
  snapshot?: Record<string, any>;
  deltaOps?: { op: string; path: string; value: any }[];
  content?: Record<string, any>;
  name?: string;
  value?: Record<string, any>;
  code?: string;
  message?: string;
}

export interface AgUiRunArgs {
  queryText?: string;
  chatId?: number;
  agentId?: number;
  dataSetId?: number;
  queryFilters?: any;
  /** 切换候选 run：只带 parseId */
  queryId?: number;
  parseId?: number;
  runId?: string;
}

export interface AgUiRunHandlers {
  /** 每个阶段开始（TOOL_CALL_START）回调 */
  onStageChange?: (stage: AgUiStage) => void;
  /** 任意 AG-UI 事件（状态机外部钩子，一般测试/调试用） */
  onEvent?: (event: AgUiEvent) => void;
}

export interface AgUiRunResult {
  runId?: string;
  events: AgUiEvent[];
}

const prefix = isMobile ? '/openapi' : '/api';

function createIdleController(idleTimeoutMs: number) {
  const controller = new AbortController();
  let timer: any = setTimeout(() => controller.abort(), idleTimeoutMs);
  const reset = () => {
    clearTimeout(timer);
    timer = setTimeout(() => controller.abort(), idleTimeoutMs);
  };
  const clear = () => clearTimeout(timer);
  return { controller, reset, clear };
}

/**
 * 发起一次 AG-UI 编排流并消费事件。
 * 正常结束返回全部事件；失败按失败类别 reject：
 * - isAgUiUnavailable：流不可用（HTTP 非 200 / fetch 不可用）→ 上层回退 REST；
 * - isAgUiRunError：服务端 RUN_ERROR（code/message 为真实原因）→ 上层回退 REST；
 * - isAgUiIdleTimeout：空闲超时 → 不回退（避免重复解析）。
 */
export async function runAgUiChat(
  args: AgUiRunArgs,
  handlers: AgUiRunHandlers = {},
  idleTimeoutMs: number = AG_UI_STREAM_IDLE_TIMEOUT_MS
): Promise<AgUiRunResult> {
  if (typeof fetch !== 'function') {
    throw Object.assign(new Error('fetch streaming not supported'), {
      isAgUiUnavailable: true,
    });
  }
  const { controller, reset, clear } = createIdleController(idleTimeoutMs);
  const headers: Record<string, string> = { 'Content-Type': 'application/json' };
  const token = getToken();
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }
  try {
    const resp = await fetch(`${prefix}/chat/query/stream`, {
      method: 'POST',
      headers,
      body: JSON.stringify(args),
      signal: controller.signal,
    });
    if (!resp.ok || !resp.body) {
      throw Object.assign(new Error(`HTTP ${resp.status}`), { isAgUiUnavailable: true });
    }
    const reader = resp.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    const events: AgUiEvent[] = [];
    while (true) {
      const { done, value } = await reader.read();
      if (done) {
        break;
      }
      // 任何字节到达都算「有活动」：重置空闲计时
      reset();
      buffer += decoder.decode(value, { stream: true });
      let frameEnd = buffer.indexOf('\n\n');
      while (frameEnd >= 0) {
        const frame = buffer.slice(0, frameEnd);
        buffer = buffer.slice(frameEnd + 2);
        frameEnd = buffer.indexOf('\n\n');
        const event = parseFrame(frame);
        if (!event) {
          continue; // keep-alive 注释行等
        }
        events.push(event);
        handlers.onEvent?.(event);
        if (event.type === 'TOOL_CALL_START' && event.toolCallName) {
          handlers.onStageChange?.(event.toolCallName as AgUiStage);
        }
        if (event.type === 'RUN_ERROR') {
          throw Object.assign(new Error(event.message || 'ag-ui run error'), {
            isAgUiRunError: true,
            agUiErrorCode: event.code,
          });
        }
      }
    }
    return { runId: events.find(e => e.runId)?.runId, events };
  } catch (e: any) {
    if (controller.signal.aborted && !e?.isAgUiRunError) {
      throw Object.assign(
        new Error(`ag-ui stream idle timeout (${idleTimeoutMs}ms)`),
        { isAgUiIdleTimeout: true }
      );
    }
    throw e;
  } finally {
    clear();
  }
}

/** 解析单个 SSE 帧；无名帧（keep-alive 注释行）返回 undefined */
function parseFrame(frame: string): AgUiEvent | undefined {
  const lines = frame.split('\n');
  const eventLine = lines.find(line => line.startsWith('event:'));
  if (!eventLine) {
    return undefined;
  }
  const eventName = eventLine.slice(6).trim();
  const dataText = lines
    .filter(line => line.startsWith('data:'))
    .map(line => line.slice(5).trim())
    .join('\n');
  let data: any = {};
  try {
    data = dataText ? JSON.parse(dataText) : {};
  } catch (ignore) {
    data = {};
  }
  return { type: eventName as AgUiEventType, ...data };
}
