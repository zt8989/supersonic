import {
  ChatContextType,
  DateInfoType,
  EntityInfoType,
  FilterItemType,
  MsgDataType,
  ParseStateEnum,
  ParseTimeCostType,
  RangeValue,
  SimilarQuestionType,
} from '../../common/type';
import { createContext, useEffect, useRef, useState } from 'react';
import {
  deleteQuery,
  switchEntity,
} from '../../service';
import { chatQueryViaAgUiStream } from '../../service/agUiChat';
import type { A2uiMessage } from '../../service/agUiStateMachine';
import { extractDataModel } from '../../service/agUiStateMachine';
import A2uiRenderer from '../A2uiRenderer';
import { PARSE_ERROR_TIP, PREFIX_CLS, SEARCH_EXCEPTION_TIP } from '../../common/constants';
import { parseRequestErrorTip } from '../../utils/utils';
import { message, Spin } from 'antd';
import IconFont from '../IconFont';
import ExpandParseTip from './ExpandParseTip';
import ParseTip from './ParseTip';
import ExecuteItem from './ExecuteItem';
import { isMobile } from '../../utils/utils';
import classNames from 'classnames';
import Tools from '../Tools';
import SqlItem from './SqlItem';
import SimilarQuestionItem from './SimilarQuestionItem';
import { AgentType } from '../../Chat/type';
import dayjs, { Dayjs } from 'dayjs';
import { exportCsvFile, exportTextFile } from '../../utils/utils';
import { useMethodRegister } from '../../hooks';

type Props = {
  msg: string;
  conversationId?: number;
  questionId?: number;
  modelId?: number;
  agentId?: number;
  score?: number;
  filter?: any[];
  parseInfos?: ChatContextType[];
  parseTimeCostValue?: ParseTimeCostType;
  msgData?: MsgDataType;
  triggerResize?: boolean;
  isDeveloper?: boolean;
  integrateSystem?: string;
  executeItemNode?: React.ReactNode;
  renderCustomExecuteNode?: boolean;
  isSimpleMode?: boolean;
  isDebugMode?: boolean;
  currentAgent?: AgentType;
  isLastMessage?: boolean;
  onMsgDataLoaded?: (data: MsgDataType, valid: boolean, isRefresh?: boolean) => void;
  onUpdateMessageScroll?: () => void;
  onSendMsg?: (msg: string) => void;
};

export const ChartItemContext = createContext({
  register: (...args: any[]) => {},
  call: (...args: any[]) => {},
});

const ChatItem: React.FC<Props> = ({
  msg,
  conversationId,
  questionId,
  modelId,
  agentId,
  score,
  filter,
  triggerResize,
  parseInfos,
  parseTimeCostValue,
  msgData,
  isDeveloper,
  integrateSystem,
  executeItemNode,
  renderCustomExecuteNode,
  isSimpleMode,
  currentAgent,
  isDebugMode,
  isLastMessage,
  onMsgDataLoaded,
  onUpdateMessageScroll,
  onSendMsg,
}) => {
  const [parseLoading, setParseLoading] = useState(false);
  const [parseTimeCost, setParseTimeCost] = useState<ParseTimeCostType>();
  const [parseInfo, setParseInfo] = useState<ChatContextType>();
  const [parseInfoOptions, setParseInfoOptions] = useState<ChatContextType[]>([]);
  const [preParseInfoOptions, setPreParseInfoOptions] = useState<ChatContextType[]>([]);
  const [parseTip, setParseTip] = useState('');
  const [executeMode, setExecuteMode] = useState(false);
  const [preParseMode, setPreParseMode] = useState(false);
  const [showExpandParseTip, setShowExpandParseTip] = useState(false);
  const [executeLoading, setExecuteLoading] = useState(false);
  const [executeTip, setExecuteTip] = useState('');
  const [executeErrorMsg, setExecuteErrorMsg] = useState('');
  const [data, setData] = useState<MsgDataType>();
  const [entitySwitchLoading, setEntitySwitchLoading] = useState(false);
  const [dimensionFilters, setDimensionFilters] = useState<FilterItemType[]>([]);
  const [dateInfo, setDateInfo] = useState<DateInfoType>({} as DateInfoType);
  const [entityInfo, setEntityInfo] = useState<EntityInfoType>({} as EntityInfoType);
  const [dataCache, setDataCache] = useState<Record<number, { tip: string; data?: MsgDataType }>>(
    {}
  );
  const [isParserError, setIsParseError] = useState<boolean>(false);
  // AG-UI 全链路流：服务端推送的 A2UI v1.0 官方消息（createSurface/updateDataModel/updateComponents）
  const [a2uiMessages, setA2uiMessages] = useState<A2uiMessage[]>([]);
  // 流式期间的增量快照：节点逐个出现，RUN_ERROR 时已出现的节点保留
  const liveA2uiRef = useRef<A2uiMessage[]>([]);
  // 顶部思考过程：流式 TOOL_CALL_ARGS 增量文本与进行中状态
  const [streamingThinking, setStreamingThinking] = useState<string>();
  const [thinkingActive, setThinkingActive] = useState(false);
  // 大模型流式阶段（issue #69）：thinking=模型思考中 / message=模型生成中，解析结束后复位
  const [parseStage, setParseStage] = useState<'thinking' | 'message'>();
  // 最新会话 id：会话切换瞬间挂起中的发送以最新会话为准，不再落进旧会话 (issue #27)
  const conversationIdRef = useRef<number | undefined>(conversationId);
  useEffect(() => {
    conversationIdRef.current = conversationId;
  }, [conversationId]);
  const resetState = () => {
    setParseLoading(false);
    setParseTimeCost(undefined);
    setParseInfo(undefined);
    setParseInfoOptions([]);
    setPreParseMode(false);
    setShowExpandParseTip(false);
    setPreParseInfoOptions([]);
    setParseTip('');
    setExecuteMode(false);
    setDimensionFilters([]);
    setData(undefined);
    setExecuteErrorMsg('');
    setDateInfo({} as DateInfoType);
    setEntityInfo({} as EntityInfoType);
    setDataCache({});
    setIsParseError(false);
    setA2uiMessages([]);
    setStreamingThinking(undefined);
    setThinkingActive(false);
    liveA2uiRef.current = [];
  };

  const prefixCls = `${PREFIX_CLS}-item`;

  const updateData = (res: Result<MsgDataType>) => {
    let tip: string = '';
    let data: MsgDataType | undefined = undefined;
    const { queryColumns, queryResults, queryState, queryMode, response, chatContext, errorMsg } =
      res.data || {};
    setExecuteErrorMsg(errorMsg);
    if (res.code === 400 || res.code === 401 || res.code === 412) {
      tip = res.msg;
    } else if (res.code !== 200) {
      tip = SEARCH_EXCEPTION_TIP;
    } else if (queryState !== 'SUCCESS') {
      tip = response && typeof response === 'string' ? response : SEARCH_EXCEPTION_TIP;
    } else if (
      (queryColumns && queryColumns.length > 0 && queryResults) ||
      queryMode === 'WEB_PAGE' ||
      queryMode === 'WEB_SERVICE' ||
      queryMode === 'PLAIN_TEXT'
    ) {
      data = res.data;
      tip = '';
    }
    if (chatContext) {
      setDataCache({ ...dataCache, [chatContext!.id!]: { tip, data } });
    }
    if (data) {
      setData(data);
      setExecuteTip('');
      return true;
    }
    setExecuteTip(tip || SEARCH_EXCEPTION_TIP);
    return false;
  };

  /** AG-UI 流式增量快照统一上屏（逐节点出现 + 顶部思考过程） */
  const applyAgUiProgress = (
    targetChatId: number | undefined,
    progress: {
      a2uiMessages: A2uiMessage[];
      state: { thinkingText?: string };
      finished: boolean;
      error?: { code?: string; message?: string };
    }
  ) => {
    if (conversationIdRef.current !== targetChatId || progress.a2uiMessages.length === 0) {
      return;
    }
    liveA2uiRef.current = progress.a2uiMessages;
    setA2uiMessages(progress.a2uiMessages);
    setExecuteMode(true);
    if (progress.state.thinkingText) {
      setStreamingThinking(progress.state.thinkingText);
    }
    setThinkingActive(!progress.finished && !progress.error);
  };

  /** AG-UI 流式终态统一上屏（sendMsg / 切换候选 / 重新查询共用） */
  const applyAgUiResult = (
    targetChatId: number | undefined,
    result: {
      parseInfos: any[];
      a2uiMessages: A2uiMessage[];
      data: any;
    },
    isSwitch = false
  ) => {
    setParseLoading(false);
    setParseStage(undefined);
    setA2uiMessages(result.a2uiMessages);
    setData(result.data);
    setExecuteMode(true);
    onMsgDataLoaded?.(
      {
        ...result.data,
        parseInfos: isSwitch ? result.parseInfos : result.parseInfos.slice(0, 5),
        queryId: result.data.queryId,
      },
      true,
      isSwitch
    );
  };

  const updateDimensionFitlers = (filters: FilterItemType[]) => {
    setDimensionFilters(
      filters.sort((a, b) => {
        if (a.name < b.name) {
          return -1;
        }
        if (a.name > b.name) {
          return 1;
        }
        return 0;
      })
    );
  };

  const sendMsg = async () => {
    // 以最新会话 id 为准，避免会话切换瞬间消息发进旧会话 (issue #27)
    const targetChatId = conversationIdRef.current;
    setParseLoading(true);
    setParseStage(undefined);
    // 优先走 AG-UI 全链路流（解析 + 服务端自动执行 top-1，SQL 不经过前端）
    try {
      const result = await chatQueryViaAgUiStream(
        {
          queryText: msg,
          chatId: targetChatId,
          agentId,
          dataSetId: modelId,
          queryFilters: filter ? { filters: filter } : undefined,
        },
        stage => {
          if (conversationIdRef.current !== targetChatId) {
            return;
          }
          // 复用现有等待文案：解析阶段→模型思考中，执行阶段→模型生成中
          setParseStage(stage === 'sql_execute' ? 'message' : 'thinking');
        },
        undefined,
        progress => {
          // 逐节点逐行出现：A2UI 消息到达即渲染（TOOL_CALL → 节点出现）
          if (
            conversationIdRef.current !== targetChatId ||
            progress.a2uiMessages.length === 0
          ) {
            return;
          }
          liveA2uiRef.current = progress.a2uiMessages;
          setA2uiMessages(progress.a2uiMessages);
          setExecuteMode(true);
          // 顶部思考过程：流式增量 + 进行中状态（结束后折叠为已完成）
          if (progress.state.thinkingText) {
            setStreamingThinking(progress.state.thinkingText);
          }
          setThinkingActive(!progress.finished && !progress.error);
        }
      );
      if (conversationIdRef.current !== targetChatId) {
        return;
      }
      if (!result.data) {
        throw Object.assign(new Error('ag-ui stream returned no data'), {
          isAgUiRunError: true,
        });
      }
      setParseLoading(false);
      setParseStage(undefined);
      const parseInfos = result.parseInfos.slice(0, 5);
      if (parseInfos.length > 1) {
        setPreParseInfoOptions(parseInfos);
        setShowExpandParseTip(true);
        setPreParseMode(true);
      }
      setParseInfoOptions(parseInfos);
      setParseInfo(parseInfos[0] || ({ queryId: result.data.queryId } as any));
      setA2uiMessages(result.a2uiMessages);
      setData(result.data);
      setExecuteMode(true);
      onMsgDataLoaded?.(
        {
          ...result.data,
          parseInfos,
          queryId: result.data.queryId,
        },
        true
      );
      return;
    } catch (e: any) {
      if (e?.isAgUiIdleTimeout) {
        // 空闲超时是真实失败，回退会重复发起解析
        if (conversationIdRef.current !== targetChatId) {
          return;
        }
        setParseTip(parseRequestErrorTip(e));
        setParseLoading(false);
        setParseStage(undefined);
        return;
      }
      // RUN_ERROR：已出现的节点保留并显示错误，不再回退 REST 重复解析
      if (e?.isAgUiRunError && liveA2uiRef.current.length > 0) {
        if (conversationIdRef.current !== targetChatId) {
          return;
        }
        setA2uiMessages(liveA2uiRef.current);
        setExecuteMode(true);
        setExecuteTip(e.message || '查询失败');
        setParseLoading(false);
        setParseStage(undefined);
        return;
      }
      // 流不可用（isAgUiUnavailable）/其他失败：聊天界面只走流式链路，不再回退同步 REST
      if (conversationIdRef.current !== targetChatId) {
        return;
      }
      setParseTip(parseRequestErrorTip(e));
      setParseLoading(false);
      setParseStage(undefined);
    }
  };

  const initChatItem = (msg, msgData) => {
    if (msgData) {
      // 后端持久化的解析终态：FAILED 历史项直接展示失败原因，不再落进执行分支误报“数据库繁忙” (issue #53)
      if (msgData.parseState === ParseStateEnum.FAILED) {
        setParseTip(msgData.parseErrorMsg || PARSE_ERROR_TIP);
        return;
      }
      const parseInfoOptionsValue =
        parseInfos && parseInfos.length > 0
          ? parseInfos.map(item => ({ ...item, queryId: msgData.queryId }))
          : [{ ...msgData.chatContext, queryId: msgData.queryId }];
      const parseInfoValue = parseInfoOptionsValue[0];
      setParseInfoOptions(parseInfoOptionsValue);
      setParseInfo(parseInfoValue);
      setParseTimeCost(parseTimeCostValue);
      updateDimensionFitlers(parseInfoValue.dimensionFilters || []);
      setDateInfo(parseInfoValue.dateInfo);
      setExecuteMode(true);
      // 历史 AG-UI 卡片重建：还原与直播 run 同一个 A2UI surface（同 surfaceId/组件 id/dataModel），
      // 不再回退旧渲染器显示空卡片/“数据查询失败”
      if (msgData.a2uiMessages?.length) {
        setA2uiMessages(msgData.a2uiMessages);
      }
      updateData({ code: 200, data: msgData, msg: 'success' });
    } else if (msg) {
      sendMsg();
    }
  };

  useEffect(() => {
    if (data !== undefined || executeTip !== '' || parseLoading) {
      return;
    }
    initChatItem(msg, msgData);
  }, [msg, msgData]);

  const onSwitchEntity = async (entityId: string) => {
    setEntitySwitchLoading(true);
    const res = await switchEntity(entityId, data?.chatContext?.modelId, conversationId || 0);
    setEntitySwitchLoading(false);
    setData(res.data);
    const { chatContext, entityInfo } = res.data || {};
    const chatContextValue = { ...(chatContext || {}), queryId: parseInfo?.queryId };
    setParseInfo(chatContextValue);
    setEntityInfo(entityInfo);
    updateDimensionFitlers(chatContextValue?.dimensionFilters || []);
    setDateInfo(chatContextValue?.dateInfo);
    setDataCache({ ...dataCache, [chatContextValue.id!]: { tip: '', data: res.data } });
  };

  const onFiltersChange = (dimensionFilters: FilterItemType[]) => {
    setDimensionFilters(dimensionFilters);
  };

  const onDateInfoChange = (dates: [Dayjs | null, Dayjs | null] | null) => {
    if (dates && dates[0] && dates[1]) {
      const [start, end] = dates;
      setDateInfo({
        ...(dateInfo || {}),
        startDate: dayjs(start).format('YYYY-MM-DD'),
        endDate: dayjs(end).format('YYYY-MM-DD'),
        dateMode: 'BETWEEN',
        unit: 0,
      });
    }
  };

  const handlePresetClick = (range: RangeValue) => {
    setDateInfo({
      ...(dateInfo || {}),
      startDate: dayjs(range[0]).format('YYYY-MM-DD'),
      endDate: dayjs(range[1]).format('YYYY-MM-DD'),
      dateMode: 'BETWEEN',
      unit: 0,
    });
  };

  /** 重新查询/修正S2SQL 重新执行的流式统一入口：queryId+parseId + 服务端覆盖条件（聊天 UI 不再走同步 REST） */
  const runRequeryStream = async (
    overrides: { dateInfo?: any; dimensionFilters?: any[]; editedStatement?: string },
    settleLoading: 'execute' | 'switch' = 'execute'
  ) => {
    const targetChatId = conversationIdRef.current;
    const { id: parseId, queryId } = parseInfo || ({} as any);
    if (!targetChatId || targetChatId !== conversationId || !queryId || !parseId) {
      return;
    }
    if (settleLoading === 'switch') {
      setEntitySwitchLoading(true);
    } else {
      setExecuteLoading(true);
    }
    try {
      const result = await chatQueryViaAgUiStream(
        { queryId, parseId, chatId: targetChatId, agentId, ...overrides },
        undefined,
        undefined,
        progress => applyAgUiProgress(targetChatId, progress)
      );
      if (conversationIdRef.current !== targetChatId) {
        return;
      }
      if (!result.data) {
        throw Object.assign(new Error('ag-ui stream returned no data'), {
          isAgUiRunError: true,
        });
      }
      setParseInfoOptions(result.parseInfos);
      applyAgUiResult(targetChatId, { ...result, parseInfos: parseInfoOptions }, true);
    } catch (e: any) {
      if (conversationIdRef.current === targetChatId) {
        setExecuteTip(e?.message || '查询失败');
      }
    } finally {
      if (settleLoading === 'switch') {
        setEntitySwitchLoading(false);
      } else {
        setExecuteLoading(false);
      }
    }
  };

  /** 修正 S2SQL 编辑后重新执行（A2UI SqlView「重新执行」入口）：走流式重新查询 run */
  const executeEditedSql = async (editedSql: string) => {
    await runRequeryStream({ editedStatement: editedSql });
  };

  /** 重新查询（ParseTip/ExpandParseTip 刷新）：按当前筛选与日期范围走流式重查 */
  const onRefresh = async (parseInfoValue?: ChatContextType) => {
    if (parseInfoValue) {
      setParseInfo(parseInfoValue);
    }
    await runRequeryStream(
      { dateInfo, dimensionFilters },
      parseInfoValue ? 'switch' : 'execute'
    );
  };

  /** 重新查询（意图解析节点筛选行/日期快捷范围）：按新日期范围走流式重查 */
  const executeRequery = async (range?: { startDate: string; endDate: string }) => {
    const nextDateInfo = range
      ? {
          ...(dateInfo || {}),
          startDate: range.startDate,
          endDate: range.endDate,
          dateMode: 'BETWEEN',
          unit: 0,
        }
      : dateInfo;
    setDateInfo(nextDateInfo as DateInfoType);
    await runRequeryStream({ dateInfo: nextDateInfo });
  };

  /** 节点按钮动作（导出日志等） */
  const handleNodeAction = (action: string) => {
    if (action !== 'export_log') {
      return;
    }
    const dataModel = extractDataModel(a2uiMessages) || {};
    const logContent = JSON.stringify(
      {
        queryId: dataModel.queryId,
        queryText: dataModel.queryText,
        parseInfo: dataModel.parseInfo,
        exportedAt: dayjs().format('YYYY-MM-DD HH:mm:ss'),
      },
      null,
      2
    );
    exportTextFile(logContent, `supersonic-workflow-${dataModel.queryId ?? ''}.log`,
      'application/json');
  };

  const deleteQueryInfo = async (queryId: number) => {
    const { code }: any = await deleteQuery(queryId);
    if (code === 200) {
      resetState();
      initChatItem(msg, undefined);
    }
  };

  const onSelectParseInfo = async (parseInfoValue: ChatContextType) => {
    setParseInfo(parseInfoValue);
    updateDimensionFitlers(parseInfoValue.dimensionFilters || []);
    setDateInfo(parseInfoValue.dateInfo);
    if (parseInfoValue.entityInfo) {
      setEntityInfo(parseInfoValue.entityInfo);
    }
    if (dataCache[parseInfoValue.id!]) {
      const { tip, data } = dataCache[parseInfoValue.id!];
      setExecuteTip(tip);
      setData(data);
      onMsgDataLoaded?.(
        {
          ...(data as any),
          parseInfos,
          queryId: parseInfoValue.queryId,
        },
        true,
        true
      );
    } else {
      // 数据查询只走流式：复用「切换候选」run（queryId+parseId，服务端取回已落库解析再执行）
      await onExpandSelectParseInfo(parseInfoValue);
    }
  };

  const onExpandSelectParseInfo = async (parseInfoValue: ChatContextType) => {
    setParseInfo(parseInfoValue);
    setPreParseMode(false);
    const { id: parseId, queryId } = parseInfoValue;
    // 与 sendMsg 一致：重发解析时以最新会话 id 为准 (issue #27)
    const targetChatId = conversationIdRef.current;
    // 「切换候选」优先走 AG-UI 流：入参只带 parseId，服务端取回已落库解析并执行
    try {
      const result = await chatQueryViaAgUiStream(
        { queryId, parseId, chatId: targetChatId, agentId },
        stage => {
          if (conversationIdRef.current === targetChatId) {
            setParseStage(stage === 'sql_execute' ? 'message' : 'thinking');
          }
        },
        undefined,
        progress => {
          if (
            conversationIdRef.current !== targetChatId ||
            progress.a2uiMessages.length === 0
          ) {
            return;
          }
          liveA2uiRef.current = progress.a2uiMessages;
          setA2uiMessages(progress.a2uiMessages);
          setExecuteMode(true);
          // 顶部思考过程：流式增量 + 进行中状态（结束后折叠为已完成）
          if (progress.state.thinkingText) {
            setStreamingThinking(progress.state.thinkingText);
          }
          setThinkingActive(!progress.finished && !progress.error);
        }
      );
      if (conversationIdRef.current !== targetChatId) {
        return;
      }
      if (!result.data) {
        throw Object.assign(new Error('ag-ui stream returned no data'), {
          isAgUiRunError: true,
        });
      }
      setParseLoading(false);
      setParseStage(undefined);
      setParseInfoOptions(result.parseInfos);
      setA2uiMessages(result.a2uiMessages);
      setData(result.data);
      setExecuteMode(true);
      onMsgDataLoaded?.(
        {
          ...result.data,
          parseInfos: result.parseInfos,
          queryId: result.data.queryId,
        },
        true,
        true
      );
      return;
    } catch (e: any) {
      if (e?.isAgUiIdleTimeout) {
        if (conversationIdRef.current !== targetChatId) {
          return;
        }
        setParseTip(parseRequestErrorTip(e));
        setParseLoading(false);
        setParseStage(undefined);
        return;
      }
      // 流不可用或 RUN_ERROR：聊天界面只走流式链路，展示失败原因（不回退同步 REST）
      if (conversationIdRef.current !== targetChatId) {
        return;
      }
      setParseTip(e?.message || PARSE_ERROR_TIP);
      setParseLoading(false);
      setParseStage(undefined);
    }
  };

  const onExportData = () => {
    const { queryColumns, queryResults } = data || {};
    if (!!queryResults && !!queryColumns) {
      const exportData = queryResults.map(item => {
        return queryColumns.reduce((result, column) => {
          result[column.name || column.nameEn] = item[column.nameEn];
          return result;
        }, {});
      });
      if (exportData.length === 0) {
        message.error('该条消息暂不支持该操作');
        return;
      }
      exportCsvFile(exportData);
    }
  };

  const onSelectQuestion = (question: SimilarQuestionType) => {
    onSendMsg?.(question.queryText);
  };

  const contentClass = classNames(`${prefixCls}-content`, {
    [`${prefixCls}-content-mobile`]: isMobile,
  });

  const { llmReq, llmResp } = parseInfo?.properties?.CONTEXT || {};

  const { register, call } = useMethodRegister(() => message.error('该条消息暂不支持该操作'));

  let actualQueryText=parseInfo?.properties?.CONTEXT?.queryText //  2025-05-27 增加判空，防止出现上下文没有 queryText 的情况
  actualQueryText=actualQueryText==null?msg:actualQueryText
  return (
    <ChartItemContext.Provider value={{ register, call }}>
      <div className={prefixCls}>
        {!isMobile && <IconFont type="icon-zhinengsuanfa" className={`${prefixCls}-avatar`} />}
        <div className={isMobile ? `${prefixCls}-mobile-msg-card` : ''}>
          <div className={`${prefixCls}-time`}>
            {parseTimeCost?.parseStartTime
              ? dayjs(parseTimeCost.parseStartTime).format('M月D日 HH:mm')
              : ''}
          </div>
          <div className={contentClass}>
            <>
              {/* 多候选时必须给用户可见反馈：无论 agent 是否开启反馈能力都渲染候选卡片 (issue #27) */}
              {!questionId && showExpandParseTip && (
                <div style={{ marginBottom: 10 }}>
                  <ExpandParseTip
                    isSimpleMode={isSimpleMode}
                    parseInfoOptions={preParseInfoOptions}
                    agentId={agentId}
                    integrateSystem={integrateSystem}
                    parseTimeCost={parseTimeCost?.parseTime}
                    isDeveloper={isDeveloper}
                    onSelectParseInfo={onExpandSelectParseInfo}
                    onSwitchEntity={onSwitchEntity}
                    onFiltersChange={onFiltersChange}
                    onDateInfoChange={onDateInfoChange}
                    onRefresh={onRefresh}
                    handlePresetClick={handlePresetClick}
                  />
                </div>
              )}

              {/* a2ui workflow 布局已渲染意图解析/SQL 生成节点时不再重复渲染 ParseTip */}
              {!preParseMode && a2uiMessages.length === 0 && (
                <ParseTip
                  isSimpleMode={isSimpleMode}
                  parseLoading={parseLoading}
                  parseStage={parseStage}
                  parseInfoOptions={parseInfoOptions}
                  parseTip={parseTip}
                  currentParseInfo={parseInfo}
                  agentId={agentId}
                  dimensionFilters={dimensionFilters}
                  dateInfo={dateInfo}
                  entityInfo={entityInfo}
                  integrateSystem={integrateSystem}
                  parseTimeCost={parseTimeCost?.parseTime}
                  isDeveloper={isDeveloper}
                  onSelectParseInfo={onSelectParseInfo}
                  onSwitchEntity={onSwitchEntity}
                  onFiltersChange={onFiltersChange}
                  onDateInfoChange={onDateInfoChange}
                  onRefresh={() => {
                    onRefresh();
                  }}
                  handlePresetClick={handlePresetClick}
                />
              )}
            </>

            {executeMode && (
              <Spin spinning={entitySwitchLoading}>
                <div style={{ minHeight: 50 }}>
                  {!isMobile &&
                    parseInfo?.sqlInfo &&
                    isDeveloper &&
                    isDebugMode &&
                    !isSimpleMode && (
                      <SqlItem
                        agentId={agentId}
                        queryId={parseInfo.queryId}
                        question={actualQueryText}
                        llmReq={llmReq}
                        llmResp={llmResp}
                        integrateSystem={integrateSystem}
                        queryMode={parseInfo.queryMode}
                        sqlInfo={parseInfo.sqlInfo}
                        sqlTimeCost={parseTimeCost?.sqlTime}
                        executeErrorMsg={executeErrorMsg}
                      />
                    )}
                  {a2uiMessages.length > 0 ? (
                    <A2uiRenderer
                      messages={a2uiMessages}
                      activeParseId={parseInfo?.id}
                      sqlReexecuting={executeLoading}
                      onReexecuteEditedSql={executeEditedSql}
                      onSwitchCandidate={candidateParseId => {
                        if (parseInfo?.queryId) {
                          onExpandSelectParseInfo({
                            ...parseInfo,
                            id: candidateParseId,
                          } as ChatContextType);
                        }
                      }}
                      onRequery={executeRequery}
                      onNodeAction={handleNodeAction}
                      requeryLoading={executeLoading}
                      streamingThinking={streamingThinking}
                      thinkingActive={thinkingActive}
                    />
                  ) : (
                    <ExecuteItem
                      isSimpleMode={isSimpleMode}
                      queryId={parseInfo?.queryId}
                      question={actualQueryText}
                      queryMode={parseInfo?.queryMode}
                      executeLoading={executeLoading}
                      executeTip={executeTip}
                      executeErrorMsg={executeErrorMsg}
                      chartIndex={0}
                      data={data}
                      triggerResize={triggerResize}
                      executeItemNode={executeItemNode}
                      isDeveloper={isDeveloper}
                      renderCustomExecuteNode={renderCustomExecuteNode}
                    />
                  )}
                </div>
              </Spin>
            )}
            {executeMode &&
              !executeLoading &&
              !isSimpleMode &&
              parseInfo?.queryMode !== 'PLAIN_TEXT' && (
                <SimilarQuestionItem
                  queryId={parseInfo?.queryId}
                  defaultExpanded={parseTip !== '' || executeTip !== ''}
                  similarQueries={data?.similarQueries}
                  onSelectQuestion={onSelectQuestion}
                />
              )}
          </div>
          {(parseTip !== '' || (executeMode && !executeLoading)) &&
            parseInfo?.queryMode !== 'PLAIN_TEXT' && (
              <Tools
                isLastMessage={isLastMessage}
                queryId={parseInfo?.queryId || 0}
                scoreValue={score}
                isParserError={isParserError}
                onExportData={() => {
                  onExportData();
                }}
                isSimpleMode={isSimpleMode}
                onReExecute={queryId => {
                  deleteQueryInfo(queryId);
                }}
              />
            )}
        </div>
      </div>
    </ChartItemContext.Provider>
  );
};

export default ChatItem;
