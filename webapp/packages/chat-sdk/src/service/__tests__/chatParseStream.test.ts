import { chatParse } from '../index';
import { parseRequestErrorTip } from '../../utils/utils';
import { STREAM_IDLE_TIMEOUT_MS, STREAM_IDLE_TIMEOUT_TIP } from '../../common/constants';
import axiosInstance from '../axiosInstance';

jest.mock('../axiosInstance', () => ({
  __esModule: true,
  default: { post: jest.fn() },
}));

const axiosPost = axiosInstance.post as jest.Mock;

/**
 * issue #69：解析走 SSE 流式通道 + 空闲超时。
 * 覆盖：流式 parse_result 正常解析、事件阶段回调顺序、error 事件不回退、
 * 通道不可用回退 REST、空闲超时不回退并给「模型响应中断」文案。
 */

type FetchInit = { signal?: AbortSignal };
let capturedSignal: AbortSignal | undefined;

function sseFetchMock(frames: string[], opts?: { status?: number; hangReader?: boolean }) {
  capturedSignal = undefined;
  const encoder = new TextEncoder();
  return jest.fn((url: string, init: FetchInit) => {
    capturedSignal = init?.signal;
    const status = opts?.status ?? 200;
    if (status !== 200 || typeof Response === 'undefined') {
      return Promise.resolve({ ok: false, status, body: null });
    }
    let index = 0;
    const read = () => {
      if (opts?.hangReader) {
        return new Promise<any>((_resolve, reject) => {
          capturedSignal?.addEventListener('abort', () => {
            reject(new Error('The operation was aborted.'));
          });
        });
      }
      if (index < frames.length) {
        const value = encoder.encode(frames[index]);
        index += 1;
        return Promise.resolve({ done: false, value });
      }
      return Promise.resolve({ done: true, value: undefined });
    };
    return Promise.resolve({ ok: true, status, body: { getReader: () => ({ read }) } });
  });
}

beforeAll(() => {
  // jsdom 环境没有 TextEncoder/TextDecoder，service 与测试都需要
  const util = require('util');
  (global as any).TextEncoder = (global as any).TextEncoder || util.TextEncoder;
  (global as any).TextDecoder = (global as any).TextDecoder || util.TextDecoder;
});

beforeEach(() => {
  axiosPost.mockReset();
});

afterEach(() => {
  (global as any).fetch = undefined;
});

describe('chatParse SSE 流式通道与空闲超时 (issue #69)', () => {
  test('parse_result 事件正常解析，阶段回调顺序 thinking_start → message_start', async () => {
    const resultPayload = { code: 200, data: { state: 'COMPLETED', queryId: 7 } };
    (global as any).fetch = sseFetchMock([
      'event: thinking_start\ndata: {"ts":1}\n\n',
      'event: thinking_delta\ndata: {"content":"思考"}\n\n',
      'event: message_start\ndata: {"ts":2}\n\n',
      'event: message_delta\ndata: {"content":"S2"}\n\n',
      `event: parse_result\ndata: ${JSON.stringify(resultPayload)}\n\n`,
    ]);
    const stages: string[] = [];
    const result = await chatParse({ queryText: '访问量' }, stage => stages.push(stage));
    expect(result).toEqual(resultPayload);
    expect(stages).toEqual(['thinking', 'message']);
    expect(axiosPost).not.toHaveBeenCalled();
  });

  test('error 事件（大模型调用失败）原样抛出，不回退 REST', async () => {
    (global as any).fetch = sseFetchMock([
      'event: message_start\ndata: {"ts":1}\n\n',
      'event: error\ndata: {"code":"llm_call_failed","message":"大模型流式响应空闲超时"}\n\n',
    ]);
    await expect(chatParse({ queryText: '访问量' })).rejects.toMatchObject({
      streamError: true,
      message: '大模型流式响应空闲超时',
    });
    expect(axiosPost).not.toHaveBeenCalled();
  });

  test('error 事件后仍有 parse_result（规则兑底成功）时以结果为准', async () => {
    const resultPayload = { code: 200, data: { state: 'COMPLETED', queryId: 8 } };
    (global as any).fetch = sseFetchMock([
      'event: error\ndata: {"code":"llm_stream_error","message":"Failed to connect"}\n\n',
      `event: parse_result\ndata: ${JSON.stringify(resultPayload)}\n\n`,
    ]);
    const result = await chatParse({ queryText: '访问量' });
    expect(result).toEqual(resultPayload);
    expect(axiosPost).not.toHaveBeenCalled();
  });

  test('流式通道不可用（HTTP 404，老后端）时回退 REST 同步解析', async () => {
    (global as any).fetch = sseFetchMock([], { status: 404 });
    axiosPost.mockResolvedValue({ code: 200, data: { state: 'COMPLETED', queryId: 1 } });
    const result = await chatParse({ queryText: '访问量' });
    expect(result).toEqual({ code: 200, data: { state: 'COMPLETED', queryId: 1 } });
    expect(axiosPost).toHaveBeenCalledTimes(1);
  });

  test('空闲超过 30s 无任何事件 → abort 并 reject isStreamIdleTimeout，不回退 REST', async () => {
    jest.useFakeTimers();
    try {
      (global as any).fetch = sseFetchMock([], { hangReader: true });
      const promise = chatParse({ queryText: '访问量' });
      const assertion = expect(promise).rejects.toMatchObject({
        isStreamIdleTimeout: true,
        code: 'ECONNABORTED',
      });
      // 等 fetch promise 链挂起、30s 计时器注册完成后再推时钟
      await Promise.resolve();
      await Promise.resolve();
      await Promise.resolve();
      jest.advanceTimersByTime(STREAM_IDLE_TIMEOUT_MS + 1);
      await assertion;
      expect(axiosPost).not.toHaveBeenCalled();
    } finally {
      jest.useRealTimers();
    }
  });

  test('isStreamIdleTimeout 错误展示「模型响应中断」文案', () => {
    expect(
      parseRequestErrorTip({
        isStreamIdleTimeout: true,
        code: 'ECONNABORTED',
        message: 'parse stream idle timeout',
      })
    ).toBe(STREAM_IDLE_TIMEOUT_TIP);
  });
});
