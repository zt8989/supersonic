/**
 * A2UI 渲染器：官方 @a2ui/react 渲染管线接入。
 *
 * 后端通过 AG-UI CUSTOM(a2ui) 事件下发官方 A2UI v1.0 消息
 * （createSurface → updateDataModel → updateComponents），本组件：
 * 1. 把消息喂给官方 MessageProcessor（目录：supersonic:chat 扩展目录，见 supersonicCatalog.tsx）；
 * 2. 用官方 A2uiSurface 渲染 surface（标准 Tabs/Column/Text + 扩展 Chart/Table 等）；
 * 3. Markdown 渲染通过官方 MarkdownComponentContext 接项目 MarkDown 组件。
 */
import React, { useEffect, useMemo, useState } from 'react';
import { A2uiSurface, MarkdownComponentContext } from '@a2ui/react';
import { MessageProcessor } from '@a2ui/web_core';
import type { A2uiMessage } from '../../service/agUiStateMachine';
import { supersonicChatCatalog, CandidateSelectorContext, SqlReexecuteContext, WorkflowActionsContext, ThinkingStreamContext } from './supersonicCatalog';
import MarkDown from '../ChatMsg/MarkDown';

type Props = {
  /** 顺序收到的 A2UI v1.0 官方消息 */
  messages: A2uiMessage[];
  /** 候选切换（切换候选 run：入参只带 parseId） */
  onSwitchCandidate?: (parseId: number) => void;
  activeParseId?: number;
  /** 修正 S2SQL 重新执行（走 REST execute，保持原行为） */
  onReexecuteEditedSql?: (editedSql: string, queryId?: number) => void;
  sqlReexecuting?: boolean;
  /** 重新查询（意图解析筛选行/日期快捷范围） */
  onRequery?: (range?: { startDate: string; endDate: string }) => void;
  /** Workflow 节点按钮动作（导出日志等） */
  onNodeAction?: (action: string, nodeId?: string) => void;
  requeryLoading?: boolean;
  /** 思考过程流式增量（TOOL_CALL_ARGS 累积，RUN 未结束时展示） */
  streamingThinking?: string;
  thinkingActive?: boolean;
};

/** 项目 Markdown 渲染组件（官方 Text 组件的 Markdown 管线） */
const ChatMarkdown: React.FC<{ markdown: string }> = ({ markdown }) => (
  <MarkDown markdown={markdown || ''} />
);

const A2uiRenderer: React.FC<Props> = ({
  messages,
  onSwitchCandidate,
  activeParseId,
  onReexecuteEditedSql,
  sqlReexecuting,
  onRequery,
  onNodeAction,
  requeryLoading,
  streamingThinking,
  thinkingActive,
}) => {
  const processor = useMemo(
    () =>
      new MessageProcessor([supersonicChatCatalog], undefined, {
        errorHandler: (err: any) =>
          // eslint-disable-next-line no-console
          console.warn('[a2ui] message error:', err?.error?.message || err),
      } as any),
    []
  );
  const [renderedCount, setRenderedCount] = useState(0);
  const [surfaces, setSurfaces] = useState<any[]>([]);

  // 喂新消息：只喂增量，失败不阻塞聊天主流程
  useEffect(() => {
    if (!messages?.length || messages.length <= renderedCount) {
      return;
    }
    const incoming = messages.slice(renderedCount);
    try {
      processor.processMessages(incoming as any[]);
      setRenderedCount(messages.length);
    } catch (e) {
      // eslint-disable-next-line no-console
      console.warn('[a2ui] processMessages failed:', e);
      setRenderedCount(messages.length);
    }
  }, [messages, renderedCount, processor]);

  // surface 增删时同步渲染列表
  useEffect(() => {
    const sync = () => setSurfaces(Array.from(processor.model.surfacesMap.values()));
    sync();
    const createdSub = processor.onSurfaceCreated(sync);
    const deletedSub = processor.onSurfaceDeleted(sync);
    return () => {
      createdSub.unsubscribe();
      deletedSub.unsubscribe();
    };
  }, [processor]);

  if (!messages?.length || surfaces.length === 0) {
    return null;
  }
  return (
    <CandidateSelectorContext.Provider value={{ onSwitchCandidate, activeParseId }}>
      <SqlReexecuteContext.Provider
        value={{ onReexecute: onReexecuteEditedSql, executing: sqlReexecuting }}
      >
        <WorkflowActionsContext.Provider
          value={{ onRequery, onNodeAction, requeryLoading }}
        >
        <ThinkingStreamContext.Provider
          value={{ liveText: streamingThinking, active: thinkingActive }}
        >
        <MarkdownComponentContext.Provider value={ChatMarkdown}>
          <div className="a2ui-renderer">
            {surfaces.map(surface => (
              <A2uiSurface key={surface.id} surface={surface} />
            ))}
          </div>
        </MarkdownComponentContext.Provider>
        </ThinkingStreamContext.Provider>
        </WorkflowActionsContext.Provider>
      </SqlReexecuteContext.Provider>
    </CandidateSelectorContext.Provider>
  );
};

export default A2uiRenderer;
