/**
 * AG-UI SSE 客户端（POST /api/chat/query/stream，text/event-stream）——官方 SDK 接入层。
 *
 * 使用官方 @ag-ui/client 的 HttpAgent 消费事件流（协议校验、事件类型都来自 SDK），
 * 本文件只做三件事：注入鉴权头、把应用参数放进 RunAgentInput.forwardedProps（AG-UI 标准做法）、
 * 空闲超时（任何字节到达都重置计时，超时 abort 并 reject isAgUiIdleTimeout）。
 *
 * 失败语义与官方 SDK 对齐：HTTP 错误/网络错误 → isAgUiUnavailable（上层回退 REST）；
 * 服务端 RUN_ERROR → isAgUiRunError（上层回退 REST）；空闲超时 → isAgUiIdleTimeout（不回退）。
 */
import { HttpAgent } from '@ag-ui/client';
import type { AgUiEvent } from './agUiStateMachine';
import { getToken, isMobile } from '../utils/utils';

export const AG_UI_STREAM_IDLE_TIMEOUT_MS = 30000;

export type { AgUiEvent };

/** 服务端编排的阶段名（TOOL_CALL 的 toolCallName） */
export type AgUiStage =
  | 'schema_mapping'
  | 'intent_parse'
  | 'sql_generate'
  | 'sql_correct'
  | 'sql_translate'
  | 'sql_execute';

export interface AgUiRunArgs {
  queryText?: string;
  chatId?: number;
  agentId?: number;
  dataSetId?: number;
  queryFilters?: any;
  /** 切换候选 run：只带 parseId */
  queryId?: number;
  parseId?: number;
  /** 重新查询 run：覆盖解析的日期范围 / 维度筛选 / 修正 S2SQL 重新执行 */
  dateInfo?: any;
  dimensionFilters?: any[];
  editedStatement?: string;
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

/**
 * 发起一次 AG-UI 编排流并消费事件（官方 HttpAgent）。
 * 正常结束返回全部事件；失败按失败类别 reject（见文件头注释）。
 */
export async function runAgUiChat(
  args: AgUiRunArgs,
  handlers: AgUiRunHandlers = {},
  idleTimeoutMs: number = AG_UI_STREAM_IDLE_TIMEOUT_MS
): Promise<AgUiRunResult> {
  const controller = new AbortController();
  let timer: any = setTimeout(() => controller.abort(), idleTimeoutMs);
  const reset = () => {
    clearTimeout(timer);
    timer = setTimeout(() => controller.abort(), idleTimeoutMs);
  };
  const clear = () => clearTimeout(timer);

  const headers: Record<string, string> = {};
  const token = getToken();
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }

  // 空闲超时：包装 fetch，对响应体 tee 一路只做「有字节就重置计时」
  const idleFetch: typeof fetch = async (input, init) => {
    const resp = await fetch(input, { ...(init || {}), signal: controller.signal });
    if (!resp.ok || !resp.body) {
      throw Object.assign(new Error(`HTTP ${resp.status}`), { isAgUiUnavailable: true });
    }
    const [watched, pipeline] = resp.body.tee();
    void (async () => {
      const reader = watched.getReader();
      try {
        for (;;) {
          const { done } = await reader.read();
          if (done) break;
          reset();
        }
      } catch {
        // 被 abort：由外层统一归类
      }
    })();
    return new Response(pipeline, {
      status: resp.status,
      statusText: resp.statusText,
      headers: resp.headers,
    });
  };

  const agent = new HttpAgent({ url: `${prefix}/chat/query/stream`, headers, fetch: idleFetch });

  const events: AgUiEvent[] = [];
  let runError: AgUiEvent | undefined;
  agent.subscribe({
    onEvent: params => {
      // @ag-ui/client 订阅回调参数为 {event, agent, ...}，事件本体在 event 字段
      const raw: any = (params as any)?.event ?? params;
      const agUiEvent = raw as unknown as AgUiEvent;
      events.push(agUiEvent);
      handlers.onEvent?.(agUiEvent);
      if (agUiEvent.type === 'TOOL_CALL_START' && agUiEvent.toolCallName) {
        handlers.onStageChange?.(agUiEvent.toolCallName as AgUiStage);
      }
      if (agUiEvent.type === 'RUN_ERROR') {
        runError = agUiEvent;
      }
    },
  });

  try {
    // 应用参数走 forwardedProps（AG-UI RunAgentInput 的标准扩展位），SQL 永远不经过前端
    await agent.runAgent({
      forwardedProps: args,
      messages: [],
      abortController: controller,
    } as any);
    return { runId: events.find(e => e.runId)?.runId, events };
  } catch (e: any) {
    if (controller.signal.aborted) {
      throw Object.assign(
        new Error(`ag-ui stream idle timeout (${idleTimeoutMs}ms)`),
        { isAgUiIdleTimeout: true }
      );
    }
    if (runError) {
      throw Object.assign(new Error(runError.message || 'ag-ui run error'), {
        isAgUiRunError: true,
        agUiErrorCode: runError.code,
      });
    }
    throw Object.assign(new Error(String(e?.message || e)), { isAgUiUnavailable: true });
  } finally {
    clear();
  }
}
