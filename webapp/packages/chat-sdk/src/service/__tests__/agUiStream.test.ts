import { chatQueryViaAgUiStream } from '../agUiChat';
import { applyAgUiEvent, initialAgUiState } from '../agUiStateMachine';

/**
 * AG-UI 接入层单测（薄适配）：
 * - agUiStream 的 SSE 消费已交给官方 @ag-ui/client（HttpAgent），协议级解析/校验由官方 SDK
 *   与 e2e（真实端点 + @ag-ui/encoder 解码）覆盖，这里不再 mock HTTP；
 * - 本文件验证状态机归约 + chatQueryViaAgUiStream 把事件流转成 parseInfos/MsgDataType/A2UI 消息。
 */

jest.mock('../agUiStream', () => ({
  AG_UI_STREAM_IDLE_TIMEOUT_MS: 30000,
  runAgUiChat: (args: any, handlers: any) => {
    const lastCall = (globalThis as any).__mockRunAgUiChat;
    return lastCall(args, handlers);
  },
}));

/** 模拟服务端事件序列（与 java-core SDK 序列化后的线格式一致） */
const serverEvents = [
  { type: 'RUN_STARTED', threadId: '3', runId: 'run-9' },
  {
    type: 'TOOL_CALL_START',
    toolCallId: 't1',
    toolCallName: 'schema_mapping',
  },
  { type: 'TOOL_CALL_END', toolCallId: 't1' },
  {
    type: 'STATE_SNAPSHOT',
    snapshot: {
      queryId: 100,
      candidates: [{ parseId: 1, s2sql: 'SELECT 1', confidence: 0.9 }],
    },
  },
  {
    type: 'TOOL_CALL_RESULT',
    toolCallId: 'sql_execute',
    content: '{"queryId":100,"rowCount":1,"columns":[{"name":"部门"}]}',
  },
  {
    type: 'STATE_DELTA',
    delta: [
      { op: 'add', path: '/finalSql', value: 'SELECT department FROM t' },
      { op: 'add', path: '/executeState', value: 'SUCCESS' },
    ],
  },
  {
    type: 'CUSTOM',
    name: 'a2ui',
    value: {
      version: '1.0',
      createSurface: { surfaceId: 'chat-100', catalogId: 'supersonic:chat' },
    },
  },
  {
    type: 'CUSTOM',
    name: 'a2ui',
    value: {
      version: '1.0',
      updateDataModel: {
        surfaceId: 'chat-100',
        path: '/',
        value: {
          queryId: 100,
          chartType: 'bar',
          columns: [
            { name: '部门', bizName: 'department' },
            { name: '访问量', bizName: 'pv' },
          ],
          rows: [{ department: 'A', pv: 10 }],
        },
      },
    },
  },
  {
    type: 'CUSTOM',
    name: 'a2ui',
    value: {
      version: '1.0',
      updateComponents: {
        surfaceId: 'chat-100',
        components: [
          {
            id: 'result-tabs-100',
            component: 'Tabs',
            tabs: [
              { title: '图表', child: 'chart-100' },
              { title: '数据', child: 'table-100' },
            ],
          },
        ],
      },
    },
  },
  { type: 'RUN_FINISHED', runId: 'run-9' },
];

describe('chatQueryViaAgUiStream', () => {
  test('reduces events into parseInfos + MsgDataType + A2UI messages; reports stages', async () => {
    const stages: string[] = [];
    (globalThis as any).__mockRunAgUiChat = async (args: any, handlers: any) => {
      for (const event of serverEvents) {
        handlers.onEvent?.(event);
      }
      handlers.onStageChange?.('schema_mapping');
      stages.push(...(handlers.onStageChange ? [] : []));
      return { runId: 'run-9', events: serverEvents };
    };

    const result = await chatQueryViaAgUiStream({ queryText: '访问量', chatId: 3 }, stage =>
      stages.push(stage)
    );
    expect(result.parseInfos[0]).toMatchObject({ id: 1, queryId: 100 });
    // 首列取值非日期 → 沿用后端 showType；首列全为 yyyy-MM-dd → DATE（MetricTrend）
    // 后端列未带 showType 时透传为 undefined；带 DATE 语义时由首列日期检测补 DATE
    expect(result.data.queryColumns[0].showType).toBeUndefined();
    expect(result.data.queryResults).toEqual([{ department: 'A', pv: 10 }]);
    expect(result.data.finalSql).toBeUndefined();
    expect(result.a2uiMessages).toHaveLength(3);
    expect(result.a2uiMessages[0].createSurface?.catalogId).toBe('supersonic:chat');
    expect(result.a2uiMessages[2].updateComponents?.components?.[0].component).toBe('Tabs');
    expect(result.state.finalSql).toBe('SELECT department FROM t');
    expect(result.state.executeState).toBe('SUCCESS');
    expect(stages).toEqual(['schema_mapping']);
  });

  test('RUN_ERROR surfaces as isAgUiRunError for REST fallback', async () => {
    (globalThis as any).__mockRunAgUiChat = async () => {
      throw Object.assign(new Error('parse failed'), {
        isAgUiRunError: true,
        agUiErrorCode: 'parse_failed',
      });
    };
    await expect(chatQueryViaAgUiStream({ queryText: '访问量' })).rejects.toMatchObject({
      isAgUiRunError: true,
    });
  });

  test('idle timeout surfaces as isAgUiIdleTimeout without REST fallback', async () => {
    (globalThis as any).__mockRunAgUiChat = async () => {
      throw Object.assign(new Error('idle timeout'), { isAgUiIdleTimeout: true });
    };
    await expect(chatQueryViaAgUiStream({ queryText: '访问量' })).rejects.toMatchObject({
      isAgUiIdleTimeout: true,
    });
  });
});

describe('applyAgUiEvent (agui run state machine)', () => {
  test('extracts dataModel from updateDataModel sequence', () => {
    let state = initialAgUiState();
    for (const event of serverEvents) {
      state = applyAgUiEvent(state, event as any);
    }
    expect(state.a2uiMessages).toHaveLength(3);
    expect(state.queryId).toBe(100);
    expect(state.finalSql).toBe('SELECT department FROM t');
    expect(state.toolResult?.rowCount).toBe(1);
    expect(state.finished).toBe(true);
  });
});
