import { applyAgUiEvent, initialAgUiState } from '../agUiStateMachine';

/**
 * v3 workflow 布局逐节点出现：后端分期下发 a2ui 消息，前端状态机按事件顺序
 * 累积 a2uiMessages（意图解析节点先于 SQL 生成节点先于数据查询节点）。
 */

const ev = (type: string, extra: Record<string, any> = {}): any => ({
  type,
  runId: 'run-1',
  timestamp: 1,
  schemaVersion: '1.0',
  ...extra,
});

const a2ui = (payload: Record<string, any>) =>
  ev('CUSTOM', { name: 'a2ui', value: { version: '1.0', ...payload } });

const componentById = (components: any[], id: string) =>
  components.find((component: any) => component.id === id);

describe('agUiWorkflowProgress（v3 三节点分期下发）', () => {
  test('a2ui 消息分期到达：意图解析 → SQL 生成（默认折叠）→ 数据查询骨架 → 数据 → 终态', () => {
    let state = initialAgUiState();
    const snapshots: number[] = [];
    const feed = (event: any) => {
      state = applyAgUiEvent(state, event);
      snapshots.push(state.a2uiMessages.length);
    };

    feed(ev('RUN_STARTED', { threadId: '3' }));
    // 阶段事件：意图解析
    feed(ev('TOOL_CALL_START', { toolCallId: 't1', toolCallName: 'schema_mapping' }));
    feed(ev('TOOL_CALL_END', { toolCallId: 't1', toolCallName: 'schema_mapping' }));
    feed(ev('TOOL_CALL_START', { toolCallId: 't2', toolCallName: 'intent_parse' }));
    feed(ev('TOOL_CALL_END', { toolCallId: 't2', toolCallName: 'intent_parse' }));

    // 节点 1：意图解析（createSurface + updateDataModel + updateComponents）
    feed(a2ui({ createSurface: { surfaceId: 'chat_1', catalogId: 'supersonic:chat' } }));
    feed(a2ui({ updateDataModel: { surfaceId: 'chat_1', path: '/', value: { queryId: 1 } } }));
    feed(
      a2ui({
        updateComponents: {
          surfaceId: 'chat_1',
          components: [
            { id: 'root', component: 'Column', children: ['intent_node_1'] },
            { id: 'intent_node_1', component: 'WorkflowNode', title: '意图解析' },
          ],
        },
      })
    );
    expect(state.a2uiMessages.length).toBe(3);

    // 节点 2：SQL 生成（阶段事件后出现）
    feed(ev('TOOL_CALL_START', { toolCallId: 't3', toolCallName: 'sql_generate' }));
    feed(ev('TOOL_CALL_END', { toolCallId: 't3', toolCallName: 'sql_generate' }));
    feed(a2ui({ updateDataModel: { surfaceId: 'chat_1', path: '/', value: { queryId: 1 } } }));
    feed(
      a2ui({
        updateComponents: {
          surfaceId: 'chat_1',
          components: [
            { id: 'root', component: 'Column', children: ['intent_node_1', 'sql_node_1'] },
            { id: 'intent_node_1', component: 'WorkflowNode', title: '意图解析' },
            {
              id: 'sql_node_1',
              component: 'WorkflowNode',
              title: 'SQL生成',
              collapsible: true,
              defaultCollapsed: true,
            },
          ],
        },
      })
    );
    expect(state.a2uiMessages.length).toBe(5);

    // 节点 3 骨架：数据查询
    feed(ev('TOOL_CALL_START', { toolCallId: 't4', toolCallName: 'sql_execute' }));
    feed(ev('TOOL_CALL_END', { toolCallId: 't4', toolCallName: 'sql_execute' }));
    feed(a2ui({ updateDataModel: { surfaceId: 'chat_1', path: '/', value: { queryId: 1 } } }));
    feed(
      a2ui({
        updateComponents: {
          surfaceId: 'chat_1',
          components: [
            {
              id: 'root',
              component: 'Column',
              children: ['intent_node_1', 'sql_node_1', 'result_node_1'],
            },
            { id: 'intent_node_1', component: 'WorkflowNode', title: '意图解析' },
            {
              id: 'sql_node_1',
              component: 'WorkflowNode',
              title: 'SQL生成',
              collapsible: true,
              defaultCollapsed: true,
            },
            { id: 'result_node_1', component: 'WorkflowNode', title: '数据查询' },
          ],
        },
      })
    );

    // 数据到达（TOOL_CALL_RESULT 语义对应 a2ui updateDataModel 刷新 rows）
    feed(ev('TOOL_CALL_RESULT', { toolCallId: 'r1', content: '{"rowCount":7}' }));
    feed(
      a2ui({
        updateDataModel: {
          surfaceId: 'chat_1',
          path: '/',
          value: { queryId: 1, rows: [{ company: 'A', pv: 1 }], chartType: 'bar' },
        },
      })
    );
    expect(state.a2uiMessages.length).toBe(8);

    // 终态组件表：三节点 root
    const finalComponents = state.a2uiMessages
      .map(message => message.updateComponents?.components)
      .filter(Boolean)
      .pop() as any[];
    expect(componentById(finalComponents, 'root').children).toEqual([
      'intent_node_1',
      'sql_node_1',
      'result_node_1',
    ]);
    expect(componentById(finalComponents, 'sql_node_1').defaultCollapsed).toBe(true);
    // 每个事件都产生增量快照（逐节点逐行出现）
    expect(snapshots).toHaveLength(18);
    // 快照单调不减且终态 8 条 a2ui 消息
    expect(snapshots.every((value, index) => index === 0 || value >= snapshots[index - 1])).toBe(true);
  });

  test('RUN_ERROR 中途到达：已出现的 a2ui 消息保留（节点保留并显示错误）', () => {
    let state = initialAgUiState();
    const feed = (event: any) => {
      state = applyAgUiEvent(state, event);
    };
    feed(ev('RUN_STARTED'));
    feed(a2ui({ createSurface: { surfaceId: 'chat_1', catalogId: 'supersonic:chat' } }));
    feed(a2ui({ updateDataModel: { surfaceId: 'chat_1', path: '/', value: { queryId: 1 } } }));
    feed(a2ui({ updateComponents: { surfaceId: 'chat_1', components: [] } }));
    expect(state.a2uiMessages.length).toBe(3);
    feed(ev('RUN_ERROR', { code: 'run_failed', message: '服务端执行失败' }));
    // 已出现节点保留
    expect(state.a2uiMessages.length).toBe(3);
    expect(state.error?.code).toBe('run_failed');
    expect(state.finished).toBe(false);
  });
});
