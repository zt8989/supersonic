import {
  applyAgUiEvent,
  initialAgUiState,
  isRunSuccessful,
} from '../agUiStateMachine';

/**
 * AG-UI 事件状态机：事件顺序归约、STATE 载荷字段、a2ui 组件目录、错误终态。
 */

const ev = (type: string, extra: Record<string, any> = {}): any => ({
  type,
  runId: 'run-1',
  timestamp: 1,
  schemaVersion: '1.0',
  ...extra,
});

describe('agUiStateMachine', () => {
  test('happy path: stage progress → candidates → final SQL → a2ui → finished', () => {
    let state = initialAgUiState();
    const feed = (event: any) => {
      state = applyAgUiEvent(state, event);
    };

    feed(ev('RUN_STARTED', { threadId: 3 }));
    expect(state.started).toBe(true);
    expect(state.threadId).toBe(3);

    feed(ev('TOOL_CALL_START', { toolCallId: 't1', toolCallName: 'schema_mapping' }));
    expect(state.stage).toBe('schema_mapping');
    feed(ev('TOOL_CALL_END', { toolCallId: 't1', toolCallName: 'schema_mapping' }));
    expect(state.completedStages).toContain('schema_mapping');

    feed(ev('TOOL_CALL_START', { toolCallId: 't2', toolCallName: 'sql_execute' }));
    expect(state.stage).toBe('sql_execute');

    feed(
      ev('STATE_SNAPSHOT', {
        snapshot: {
          queryId: 100,
          candidates: [{ parseId: 1, s2sql: 'SELECT 1', confidence: 0.9 }],
        },
      })
    );
    expect(state.snapshot?.candidates).toHaveLength(1);
    expect(state.snapshot?.candidates[0].parseId).toBe(1);
    expect(state.queryId).toBe(100);

    feed(
      ev('TOOL_CALL_RESULT', {
        content: { queryId: 100, rowCount: 2, columns: [{ name: '部门' }] },
      })
    );
    expect(state.toolResult?.rowCount).toBe(2);

    feed(
      ev('STATE_DELTA', {
        deltaOps: [
          { op: 'add', path: '/finalSql', value: 'SELECT department FROM t' },
          { op: 'add', path: '/executeState', value: 'SUCCESS' },
        ],
      })
    );
    expect(state.finalSql).toBe('SELECT department FROM t');
    expect(state.executeState).toBe('SUCCESS');

    feed(ev('CUSTOM', { name: 'a2ui', value: { component: { type: 'chart', queryId: 100 } } }));
    feed(ev('CUSTOM', { name: 'a2ui', value: { component: { type: 'table', queryId: 100 } } }));
    expect(state.components.map(c => c.type)).toEqual(['chart', 'table']);

    feed(ev('RUN_FINISHED'));
    expect(state.finished).toBe(true);
    expect(isRunSuccessful(state)).toBe(true);
  });

  test('RUN_ERROR is captured and run is not successful', () => {
    let state = initialAgUiState();
    state = applyAgUiEvent(state, ev('RUN_STARTED'));
    state = applyAgUiEvent(
      state,
      ev('RUN_ERROR', { code: 'llm_call_failed', message: 'timeout' })
    );
    expect(state.error?.code).toBe('llm_call_failed');
    expect(state.error?.message).toBe('timeout');
    expect(isRunSuccessful(state)).toBe(false);
  });

  test('non-a2ui custom events and non-add patches are ignored', () => {
    let state = initialAgUiState();
    state = applyAgUiEvent(state, ev('CUSTOM', { name: 'other', value: {} }));
    state = applyAgUiEvent(
      state,
      ev('STATE_DELTA', { deltaOps: [{ op: 'remove', path: '/finalSql' }] })
    );
    expect(state.components).toHaveLength(0);
    expect(state.finalSql).toBeUndefined();
  });
});
