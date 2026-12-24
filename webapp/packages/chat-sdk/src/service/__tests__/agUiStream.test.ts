import { runAgUiChat, AG_UI_STREAM_IDLE_TIMEOUT_MS } from '../agUiStream';
import { chatQueryViaAgUiStream } from '../agUiChat';

/**
 * AG-UI SSE 客户端：事件解析、空闲超时、流不可用/RUN_ERROR 回退标记、
 * 状态机接入（chatQueryViaAgUiStream 归约结果）。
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

const happyFrames = [
  'event: RUN_STARTED\ndata: {"type":"RUN_STARTED","runId":"run-9","threadId":3}\n\n',
  'event: TOOL_CALL_START\ndata: {"type":"TOOL_CALL_START","toolCallId":"t1","toolCallName":"schema_mapping"}\n\n',
  ': keep-alive\n\n',
  'event: STATE_SNAPSHOT\ndata: {"type":"STATE_SNAPSHOT","snapshot":{"queryId":100,"candidates":[{"parseId":1,"s2sql":"SELECT 1","confidence":0.9}]}}\n\n',
  'event: TOOL_CALL_RESULT\ndata: {"type":"TOOL_CALL_RESULT","content":{"queryId":100,"rowCount":1,"columns":[{"name":"部门"}]}}\n\n',
  'event: CUSTOM\ndata: {"type":"CUSTOM","name":"a2ui","value":{"action":"component.create","component":{"type":"chart","queryId":100,"chartType":"bar","columns":[{"name":"部门","bizName":"department"},{"name":"访问量","bizName":"pv"}],"data":[{"department":"A","pv":10}]}}}\n\n',
  'event: STATE_DELTA\ndata: {"type":"STATE_DELTA","deltaOps":[{"op":"add","path":"/finalSql","value":"SELECT 1"},{"op":"add","path":"/executeState","value":"SUCCESS"}]}\n\n',
  'event: RUN_FINISHED\ndata: {"type":"RUN_FINISHED"}\n\n',
];

describe('runAgUiChat', () => {
  beforeEach(() => {
    // jsdom 环境没有 TextEncoder/TextDecoder，service 与测试都需要
    const util = require('util');
    (global as any).TextEncoder = (global as any).TextEncoder || util.TextEncoder;
    (global as any).TextDecoder = (global as any).TextDecoder || util.TextDecoder;
    (global as any).Response = (global as any).Response || class Response {};
    (global as any).fetch = undefined;
  });

  test('parses AG-UI events in order and reports stages; keep-alive ignored', async () => {
    const fetchMock = sseFetchMock(happyFrames);
    (global as any).fetch = fetchMock;
    const stages: string[] = [];
    const result = await runAgUiChat({ queryText: '访问量', chatId: 3 }, {
      onStageChange: stage => stages.push(stage),
    });
    expect(fetchMock.mock.calls[0][0]).toContain('/chat/query/stream');
    const types = result.events.map(e => e.type);
    expect(types[0]).toBe('RUN_STARTED');
    expect(types[types.length - 1]).toBe('RUN_FINISHED');
    expect(types).not.toContain(undefined);
    expect(stages).toEqual(['schema_mapping']);
    expect(result.runId).toBe('run-9');
  });

  test('marks stream unavailable on HTTP error for REST fallback', async () => {
    (global as any).fetch = sseFetchMock([], { status: 404 });
    await expect(
      runAgUiChat({ queryText: '访问量' })
    ).rejects.toMatchObject({ isAgUiUnavailable: true });
  });

  test('rejects with isAgUiRunError on RUN_ERROR event', async () => {
    (global as any).fetch = sseFetchMock([
      'event: RUN_STARTED\ndata: {"type":"RUN_STARTED"}\n\n',
      'event: RUN_ERROR\ndata: {"type":"RUN_ERROR","code":"llm_call_failed","message":"timeout"}\n\n',
    ]);
    await expect(runAgUiChat({ queryText: '访问量' })).rejects.toMatchObject({
      isAgUiRunError: true,
      agUiErrorCode: 'llm_call_failed',
    });
  });

  test('idle timeout aborts the stream and rejects with isAgUiIdleTimeout', async () => {
    (global as any).fetch = sseFetchMock([
      'event: RUN_STARTED\ndata: {"type":"RUN_STARTED"}\n\n',
    ], { hangReader: true });
    // 真实定时器：50ms 无数据（hangReader 挂起）即触发空闲 abort
    const error = await runAgUiChat({ queryText: '访问量' }, {}, 50).catch(e => e);
    expect(error).toMatchObject({ isAgUiIdleTimeout: true });
  });
});

describe('chatQueryViaAgUiStream', () => {
  test('reduces events into parseInfos + MsgDataType + components', async () => {
    (global as any).fetch = sseFetchMock(happyFrames);
    const result = await chatQueryViaAgUiStream({ queryText: '访问量', chatId: 3 });
    expect(result.parseInfos[0]).toMatchObject({ id: 1, queryId: 100 });
    expect(result.data.queryColumns[0].showType).toBe('CATEGORY');
    expect(result.data.queryResults).toEqual([{ department: 'A', pv: 10 }]);
    expect(result.components[0].type).toBe('chart');
    expect(result.state.finalSql).toBe('SELECT 1');
    expect(result.state.executeState).toBe('SUCCESS');
  });

  test('RUN_ERROR surfaces as isAgUiRunError for REST fallback', async () => {
    (global as any).fetch = sseFetchMock([
      'event: RUN_STARTED\ndata: {"type":"RUN_STARTED"}\n\n',
      'event: RUN_ERROR\ndata: {"type":"RUN_ERROR","code":"parse_failed","message":"boom"}\n\n',
    ]);
    await expect(chatQueryViaAgUiStream({ queryText: '访问量' })).rejects.toMatchObject({
      isAgUiRunError: true,
    });
  });
});
