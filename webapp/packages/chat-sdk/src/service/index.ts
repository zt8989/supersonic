import axios from './axiosInstance';
import {
  ChatContextType,
  HistoryMsgItemType,
  HistoryType,
  MsgDataType,
  ParseDataType,
  SearchRecommendItem,
} from '../common/type';
import { isMobile, getToken } from '../utils/utils';
import { STREAM_IDLE_TIMEOUT_MS } from '../common/constants';

const DEFAULT_CHAT_ID = 0;

const prefix = isMobile ? '/openapi' : '/api';

export function searchRecommend(
  queryText: string,
  chatId?: number,
  modelId?: number,
  agentId?: number
) {
  return axios.post<SearchRecommendItem[]>(`${prefix}/chat/query/search`, {
    queryText,
    chatId: chatId || DEFAULT_CHAT_ID,
    modelId,
    agentId,
  });
}

export function chatQuery(queryText: string, chatId?: number, modelId?: number, filters?: any[]) {
  return axios.post<MsgDataType>(`${prefix}/chat/query/query`, {
    queryText,
    chatId: chatId || DEFAULT_CHAT_ID,
    modelId,
    queryFilters: filters
      ? {
          filters,
        }
      : undefined,
  });
}

/**
 * 解析阶段（大模型流式事件推进，issue #69）：
 * thinking 收到 thinking_start（推理模型开始思考）；message 收到 message_start（正文开始）。
 */
type ParseStreamStage = 'thinking' | 'message';

/** 解析参数（chatParse 入参） */
type ChatParseArgs = {
  queryText: string;
  chatId?: number;
  modelId?: number;
  agentId?: number;
  queryId?: number;
  parseId?: number;
  filters?: any[];
  parseInfo?: ChatContextType;
};

function buildParseRequestBody(args: ChatParseArgs) {
  return {
    queryText: args.queryText,
    chatId: args.chatId || DEFAULT_CHAT_ID,
    dataSetId: args.modelId,
    agentId: args.agentId,
    parseId: args.parseId,
    queryId: args.queryId,
    selectedParse: args.parseInfo,
    queryFilters: args.filters
      ? {
          filters: args.filters,
        }
      : undefined,
  };
}

/**
 * 走 SSE 流式通道（/chat/query/parse/stream，issue #69）消费解析事件流：
 * - 任何字节到达（含 keep-alive 注释行）都重置 30s 空闲计时；相邻事件间隔超过 STREAM_IDLE_TIMEOUT_MS
 *   （断流）主动 abort 并 reject（isStreamIdleTimeout 标记，展示「模型响应中断」）；
 * - thinking_start → 展示「模型思考中」；message_start → 「模型生成中」；
 * - parse_result 事件携带 ResultData 包装的解析结果（与 REST /parse 同构），直接 resolve；
 * - error 事件（大模型调用失败/超时，带真实原因）原样抛出，由上层展示。
 */
async function chatParseViaStream(
  args: ChatParseArgs,
  onStageChange?: (stage: ParseStreamStage) => void
): Promise<any> {
  if (typeof fetch !== 'function') {
    // 环境不支持 fetch 流式（老浏览器/测试环境）：直接走同步回退
    throw new Error('fetch streaming not supported');
  }
  const controller = new AbortController();
  let idleTimer: any = setTimeout(() => controller.abort(), STREAM_IDLE_TIMEOUT_MS);
  const resetIdleTimer = () => {
    clearTimeout(idleTimer);
    idleTimer = setTimeout(() => controller.abort(), STREAM_IDLE_TIMEOUT_MS);
  };
  const headers: Record<string, string> = { 'Content-Type': 'application/json' };
  const token = getToken();
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }
  try {
    const resp = await fetch(`${prefix}/chat/query/parse/stream`, {
      method: 'POST',
      headers,
      body: JSON.stringify(buildParseRequestBody(args)),
      signal: controller.signal,
    });
    if (!resp.ok || !resp.body) {
      throw Object.assign(new Error(`HTTP ${resp.status}`), {
        response: { status: resp.status },
      });
    }
    const reader = resp.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let result: any;
    let finished = false;
    let streamError: Error | undefined;
    while (!finished) {
      const { done, value } = await reader.read();
      if (done) {
        break;
      }
      // 任何字节到达都算「有活动」：重置空闲计时（issue #69 规则 1）
      resetIdleTimer();
      buffer += decoder.decode(value, { stream: true });
      let frameEnd = buffer.indexOf('\n\n');
      while (frameEnd >= 0) {
        const frame = buffer.slice(0, frameEnd);
        buffer = buffer.slice(frameEnd + 2);
        frameEnd = buffer.indexOf('\n\n');
        const lines = frame.split('\n');
        const eventLine = lines.find(line => line.startsWith('event:'));
        if (!eventLine) {
          continue; // keep-alive 注释行或无事件名的帧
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
        if (eventName === 'thinking_start') {
          onStageChange?.('thinking');
        } else if (eventName === 'message_start') {
          onStageChange?.('message');
        } else if (eventName === 'parse_result') {
          result = data;
          finished = true;
        } else if (eventName === 'error') {
          // 大模型流式阶段失败（超时/断流/模型错误）：先记住原因继续读——
          // 解析链路可能有规则兜底产出 parse_result（COMPLETED），此时以结果为准；
          // 若流结束都没有 parse_result，再把真实失败原因抛出
          streamError = new Error(data?.message || 'llm stream error');
          (streamError as any).streamErrorCode = data?.code;
        }
      }
    }
    if (result !== undefined) {
      return result;
    }
    if (streamError) {
      // 流结束但没有解析结果：把真实失败原因原样抛出（上层展示，不回退避免重复解析）
      throw streamError;
    }
    // 流关闭但没给结果：按通道不可用处理，上层回退同步接口
    throw new Error('parse stream closed without parse_result');
  } catch (e: any) {
    if (controller.signal.aborted) {
      // 空闲超时（我们主动 abort）：标记后抛出，不回退 REST（避免超时后又重发一次解析）
      throw Object.assign(
        new Error(`parse stream idle timeout (${STREAM_IDLE_TIMEOUT_MS}ms)`),
        { code: 'ECONNABORTED', isStreamIdleTimeout: true }
      );
    }
    if (e?.streamErrorCode) {
      // LLM 流式阶段失败已标记（error 事件）：原样抛出，不回退 REST
      e.streamError = true;
      throw e;
    }
    throw e;
  } finally {
    clearTimeout(idleTimer);
  }
}

/** 同步 REST 解析（/chat/query/parse）：老链路，流式通道不可用时回退 */
async function chatParseRest(args: ChatParseArgs): Promise<any> {
  return axios.post<ParseDataType>(`${prefix}/chat/query/parse`, buildParseRequestBody(args));
}

/**
 * 解析问答（issue #69）：优先走 SSE 流式通道（大模型流式阶段以标准事件转发，前端按空闲超时判定），
 * 通道不可用/失败时回退同步 REST 接口（保持 issue #53 的超时反馈行为）。
 * 流式空闲超时与 error 事件不回退——它们是真实失败原因，回退会导致重复发起解析。
 *
 * @param onStageChange 流式阶段回调：thinking（模型思考中）/ message（模型生成中），可用于展示状态
 */
export async function chatParse(
  args: ChatParseArgs,
  onStageChange?: (stage: ParseStreamStage) => void
) {
  try {
    return await chatParseViaStream(args, onStageChange);
  } catch (e: any) {
    if (e?.isStreamIdleTimeout || e?.streamError) {
      throw e;
    }
    return chatParseRest(args);
  }
}

export function chatExecute(
  queryText: string,
  chatId: number,
  parseInfo: ChatContextType,
  agentId?: number,
  streamingResult?:boolean
) {
  return axios.post<MsgDataType>(`${prefix}/chat/query/execute`, {
    queryText,
    agentId,
    chatId: chatId || DEFAULT_CHAT_ID,
    queryId: parseInfo.queryId,
    parseId: parseInfo.id,
    streamingResult:streamingResult
  });
}

export function getExecuteSummary(
    queryId: number
) {
  return axios.post<MsgDataType>(`${prefix}/chat/query/getExecuteSummary`, {
    queryId: queryId,
  });
}

export function switchEntity(entityId: string, modelId?: number, chatId?: number) {
  return axios.post<any>(`${prefix}/chat/query/switchQuery`, {
    queryText: entityId,
    modelId,
    chatId: chatId || DEFAULT_CHAT_ID,
  });
}

export function queryData(chatContext: Partial<ChatContextType>) {
  return axios.post<MsgDataType>(`${prefix}/chat/query/queryData`, chatContext);
}

export function getHistoryMsg(
  current: number,
  chatId: number = DEFAULT_CHAT_ID,
  pageSize: number = 10
) {
  return axios.post<HistoryType>(`${prefix}/chat/manage/pageQueryInfo?chatId=${chatId}`, {
    current,
    pageSize,
  });
}

export function querySimilarQuestions(queryId: number) {
  return axios.get<HistoryMsgItemType>(`${prefix}/chat/manage/getChatQuery/${queryId}`);
}

export function deleteQuery(queryId: number) {
  return axios.delete<any>(`${prefix}/chat/manage/${queryId}`);
}

export function queryEntities(entityId: string | number, modelId: number) {
  return axios.post<any>(`${prefix}/chat/query/choice`, {
    entityId,
    modelId,
  });
}

export function updateQAFeedback(questionId: number, score: number) {
  return axios.post<any>(
    `${prefix}/chat/manage/updateQAFeedback?id=${questionId}&score=${score}&feedback=`
  );
}

export function queryDimensionValues(
  modelId: number,
  bizName: string,
  agentId: number,
  elementID: number,
  value: string
) {
  return axios.post<any>(`${prefix}/chat/query/queryDimensionValue`, {
    modelId,
    bizName,
    agentId,
    elementID,
    value,
  });
}
