/**
 * Supersonic 聊天 A2UI 扩展目录（catalogId: supersonic:chat）。
 *
 * 基于官方 v1.0 basic catalog（@a2ui/web_core/catalogs/basic/v1）通过官方 derive 机制扩展，
 * 保留全部标准组件（Text/Tabs/Column/Row/Card...），新增 4 个业务扩展组件：
 * - Chart             结果图表（chartType + rows/columns 绑定 dataModel，bar/line/pie）
 * - Table             结果数据表（rows/columns 绑定 dataModel，含导出）
 * - MetricCard        单指标卡片
 * - CandidateSelector 候选解析切换列表
 *
 * 后端 A2UI 消息通过 createSurface.catalogId = 'supersonic:chat' 声明使用本目录。
 */
import React, { useCallback, useContext, useEffect, useRef, useState } from 'react';
import { z } from 'zod';
import { Catalog, CommonSchemas } from '@a2ui/web_core/v1_0';
import { basicCatalog } from '@a2ui/web_core/catalogs/basic/v1';
import { createComponentImplementation } from '@a2ui/react';
import {
  Button,
  Card,
  DatePicker,
  List,
  message,
  Select,
  Space,
  Statistic,
  Switch,
  Table as AntTable,
  Tag,
  Typography,
} from 'antd';
import { CopyToClipboard } from 'react-copy-to-clipboard';
import { CopyOutlined,
  DatabaseOutlined,
  DownloadOutlined,
  FileSearchOutlined,
  SearchOutlined,
  ThunderboltOutlined,
} from '@ant-design/icons';
import dayjs, { Dayjs } from 'dayjs';
import * as echarts from 'echarts';
import Bar from '../ChatMsg/Bar';
import Pie from '../ChatMsg/Pie';
import Table from '../ChatMsg/Table';
import MetricTrendChart from '../ChatMsg/MetricTrend/MetricTrendChart';
import { exportCsvFile, exportTextFile } from '../../utils/utils';

/** 候选切换回调（应用通过 React Context 注入，触发「切换候选」新 run） */
export const CandidateSelectorContext = React.createContext<{
  onSwitchCandidate?: (parseId: number) => void;
  activeParseId?: number;
}>({});

/** 思考过程流式上下文：流式期间的增量文本由状态机经应用注入（优先于 dataModel 绑定） */
export const ThinkingStreamContext = React.createContext<{
  /** 进行中的流式思考文本（TOOL_CALL_ARGS 增量累积） */
  liveText?: string;
  /** 思考进行中（RUN 未结束） */
  active?: boolean;
}>({});

/** Workflow 节点动作回调（应用注入）：重新查询（日期范围）与节点按钮（导出日志等） */
export const WorkflowActionsContext = React.createContext<{
  onRequery?: (range?: { startDate: string; endDate: string }) => void;
  onNodeAction?: (action: string, nodeId?: string) => void;
  requeryLoading?: boolean;
}>({});

export const A2UI_CATALOG_ID = 'supersonic:chat';

/** SQL 代码块（只读展示 + 复制；对齐上游：不提供编辑/执行 SQL 入口） */
const SqlCode: React.FC<{ label?: string; sql?: string }> = ({ label, sql }) => {
  const value = sql || '';
  return (
    <div className="a2ui-sql-view" data-label={label}>
      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          marginBottom: 4,
        }}
      >
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          {label}
        </Typography.Text>
        <CopyToClipboard text={value} onCopy={copied => copied && message.success('复制SQL成功', 1)}>
          <Button size="small" type="text" icon={<CopyOutlined />}>
            复制
          </Button>
        </CopyToClipboard>
      </div>
      <pre
        className="a2ui-sql-view-code"
        style={{
          background: '#f6f6f6',
          padding: 8,
          borderRadius: 4,
          whiteSpace: 'pre-wrap',
          wordBreak: 'break-all',
          margin: 0,
        }}
      >
        {value}
      </pre>
    </div>
  );
};

type ResultColumn = { name?: string; type?: string; bizName?: string };

function toMsgData(queryId: unknown, columns: ResultColumn[] | undefined, rows: any): any {
  return {
    queryId,
    queryState: 'SUCCESS',
    // ChatMsg/Bar・Table 依赖 queryColumns.showType（首列类别、其余数值）与 authorized
    queryColumns: (columns || []).map((column, index) => ({
      ...column,
      showType: index === 0 ? 'CATEGORY' : 'NUMBER',
      authorized: true,
    })),
    queryResults: rows || [],
    chatContext: { id: queryId },
    entityInfo: {},
  };
}

function typedColumns(columns: ResultColumn[] | undefined) {
  return (columns || []).map((column, index) => ({
    ...column,
    showType: index === 0 ? 'CATEGORY' : 'NUMBER',
    authorized: true,
  })) as any[];
}

/** Chart：结果图表（pie 走 Pie，其余走 Bar） */
export const ChartComponent = createComponentImplementation(
  {
    name: 'Chart',
    schema: z.object({
      queryId: z.number().optional(),
      chartType: CommonSchemas.DynamicString.optional(),
      columns: CommonSchemas.DynamicValue.optional(),
      rows: CommonSchemas.DynamicValue.optional(),
    }),
  },
  ({ props }) => {
    // eslint-disable-next-line no-console
    console.log('[chart-view] render', JSON.stringify({chartType: props.chartType, rows: (props.rows as any)?.length, cols: (props.columns as any)?.length}));
    const columns = props.columns as ResultColumn[] | undefined;
    const rows = (props.rows as Record<string, any>[] | undefined) || [];
    const data = toMsgData(props.queryId, columns, rows);
    const typed = typedColumns(columns);
    const metricField = typed.find(column => column.showType === 'NUMBER');
    const categoryField = typed.find(column => column.showType === 'CATEGORY');
    if (props.chartType === 'pie') {
      return (
        <Pie
          data={data}
          question=""
          loading={false}
          metricField={metricField}
          categoryField={categoryField}
        />
      );
    }
    return (
      <Bar data={data} question="" loading={false} metricField={metricField} />
    );
  }
);

/** Table：结果数据表（沿用现有 Table 组件与导出） */
export const TableComponent = createComponentImplementation(
  {
    name: 'Table',
    schema: z.object({
      queryId: z.number().optional(),
      columns: CommonSchemas.DynamicValue.optional(),
      rows: CommonSchemas.DynamicValue.optional(),
    }),
  },
  ({ props }) => (
    <Table
      data={toMsgData(props.queryId, props.columns as ResultColumn[] | undefined, props.rows)}
      question=""
    />
  )
);

/** MetricCard：单指标卡片 */
export const MetricCardComponent = createComponentImplementation(
  {
    name: 'MetricCard',
    schema: z.object({
      queryId: z.number().optional(),
      title: CommonSchemas.DynamicString.optional(),
      value: CommonSchemas.DynamicValue.optional(),
    }),
  },
  ({ props }) => (
    <Card size="small" className="a2ui-metric-card">
      <Statistic title={props.title} value={props.value as any} />
    </Card>
  )
);

/** CandidateSelector：候选解析切换列表 */
export const CandidateSelectorComponent = createComponentImplementation(
  {
    name: 'CandidateSelector',
    schema: z.object({
      candidates: CommonSchemas.DynamicValue.optional(),
    }),
  },
  ({ props }) => {
    const { onSwitchCandidate, activeParseId } = useContext(CandidateSelectorContext);
    const candidates =
      (props.candidates as { parseId?: number; s2sql?: string; dataSet?: string }[] | undefined) ||
      [];
    // 空值窗口防御（item 37）：数据未就绪（candidates 缺失/为空）时不下发空候选卡
    if (candidates.length === 0) {
      return null;
    }
    return (
      <Card size="small" title="候选查询">
        <List
          size="small"
          dataSource={candidates}
          renderItem={(candidate: any) => (
            <List.Item
              style={{
                cursor: 'pointer',
                background: candidate.parseId === activeParseId ? '#f0f5ff' : undefined,
              }}
              onClick={() => onSwitchCandidate?.(candidate.parseId)}
            >
              <Typography.Text ellipsis style={{ maxWidth: '100%' }}>
                {(candidate.s2sql || '').slice(0, 80) || `候选 #${candidate.parseId}`}
                {candidate.dataSet ? `（${candidate.dataSet}）` : ''}
              </Typography.Text>
            </List.Item>
          )}
        />
      </Card>
    );
  }
);

/** RecallInfo 展示组件（独立导出便于单测）：召回指标/召回维度各一个标签后跟多个值 tag */
export const RecallInfoView: React.FC<{
  metrics?: string[];
  dimensions?: string[];
}> = ({ metrics, dimensions }) => {
  const metricItems = (metrics || []).filter(
    item => typeof item === 'string' && item.length > 0,
  );
  const dimensionItems = (dimensions || []).filter(
    item => typeof item === 'string' && item.length > 0,
  );
  return (
    <div className="a2ui-recall-info" style={{ lineHeight: 2 }}>
      <div>
        <Typography.Text type="secondary">召回指标：</Typography.Text>
        {metricItems.length > 0 ? (
          metricItems.map((name: string) => (
            <Tag key={`m-${name}`} color="blue">{name}</Tag>
          ))
        ) : (
          <Typography.Text type="secondary">无</Typography.Text>
        )}
      </div>
      <div>
        <Typography.Text type="secondary">召回维度：</Typography.Text>
        {dimensionItems.length > 0 ? (
          dimensionItems.map((name: string) => (
            <Tag key={`d-${name}`}>{name}</Tag>
          ))
        ) : (
          <Typography.Text type="secondary">无</Typography.Text>
        )}
      </div>
    </div>
  );
};

/** RecallInfo：按问题召回的指标/维度（Schema 映射） */
export const RecallInfoComponent = createComponentImplementation(
  {
    name: 'RecallInfo',
    schema: z.object({
      queryId: z.number().optional(),
      metrics: CommonSchemas.DynamicValue.optional(),
      dimensions: CommonSchemas.DynamicValue.optional(),
    }),
  },
  ({ props }) => (
    <RecallInfoView
      metrics={props.metrics as string[] | undefined}
      dimensions={props.dimensions as string[] | undefined}
    />
  )
);

/** SqlView：SQL 信息 Tab（LLM 解析 S2SQL / 修正 S2SQL / 最终执行 SQL） */
export const SqlViewComponent = createComponentImplementation(
  {
    name: 'SqlView',
    schema: z.object({
      queryId: z.number().optional(),
      label: CommonSchemas.DynamicString.optional(),
      sql: CommonSchemas.DynamicString.optional(),
    }),
  },
  ({ props }) => <SqlCode label={props.label} sql={props.sql} />
);

/** Workflow 节点标题图标（A2UI icon 名 → 组件） */
const NODE_ICONS: Record<string, React.ReactNode> = {
  'file-search': <FileSearchOutlined style={{ color: '#1677ff' }} />,
  thunderbolt: <ThunderboltOutlined style={{ color: '#faad14' }} />,
  database: <DatabaseOutlined style={{ color: '#52c41a' }} />,
};

/** ThinkingProcess：顶部思考过程节点（浅色底 + 左侧细竖线，无虚线边框；流式逐字、完成折叠） */
export const ThinkingProcessComponent = createComponentImplementation(
  {
    name: 'ThinkingProcess',
    schema: z.object({
      status: CommonSchemas.DynamicString.optional(),
      text: CommonSchemas.DynamicString.optional(),
      costMs: CommonSchemas.DynamicValue.optional(),
    }),
  },
  ({ props }) => {
    const { liveText, active } = useContext(ThinkingStreamContext);
    const boundText = typeof props.text === 'string' ? props.text : '';
    const isActive = active === true || props.status === 'thinking';
    const displayText = isActive && liveText ? liveText : boundText;
    const [collapsed, setCollapsed] = useState(false);
    const [everDone, setEverDone] = useState(!isActive);
    // 思考结束（有正文且不再 active）自动折叠为「已完成（N 字，耗时）」
    useEffect(() => {
      if (!isActive && displayText) {
        setEverDone(true);
        setCollapsed(true);
      }
    }, [isActive, displayText]);
    const bodyText = displayText || (isActive ? '' : '暂无推理内容输出');
    // 原型 v6 对齐：无边框、浅黄底 + 左侧 3px 浅橙竖线
    return (
      <div
        className="a2ui-thinking"
        style={{
          background: '#fffbe6',
          border: 'none',
          boxShadow: 'none',
          borderLeft: '3px solid #ffd591',
          borderRadius: 6,
          padding: '8px 12px',
          marginBottom: 4,
        }}
      >
        <div
          style={{
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'center',
            marginBottom: collapsed ? 0 : 6,
          }}
        >
          <Space size={6}>
            <span style={{ fontSize: 14 }}>💭</span>
            <Typography.Text strong style={{ fontSize: 13 }}>
              思考过程
            </Typography.Text>
            {isActive ? (
              <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                思考中…
              </Typography.Text>
            ) : displayText ? (
              <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                {`已完成（${displayText.length} 字${
                  props.costMs != null ? `，耗时: ${props.costMs} ms` : ''
                }）`}
              </Typography.Text>
            ) : null}
          </Space>
          {everDone && (
            <Button
              size="small"
              type="text"
              className="a2ui-thinking-toggle"
              onClick={() => setCollapsed(value => !value)}
            >
              {collapsed ? '展开' : '收起'}
            </Button>
          )}
        </div>
        {!collapsed && (
          <pre
            className="a2ui-thinking-text"
            style={{
              margin: 0,
              whiteSpace: 'pre-wrap',
              wordBreak: 'break-word',
              fontSize: 12,
              lineHeight: '20px',
              maxHeight: 220,
              overflow: 'auto',
            }}
          >
            {bodyText}
          </pre>
        )}
      </div>
    );
  }
);

type NodeAction = { label?: string; action?: string };

/** WorkflowNode：workflow 节点卡片（标题图标 + 耗时 + 动作按钮 + 可折叠正文） */
export const WorkflowNodeComponent = createComponentImplementation(
  {
    name: 'WorkflowNode',
    schema: z.object({
      title: CommonSchemas.DynamicString.optional(),
      icon: z.string().optional(),
      costMs: CommonSchemas.DynamicValue.optional(),
      /** 数据查询节点：标题行右侧渲染 图表/数据 Switch（true 时） */
      viewSwitch: CommonSchemas.DynamicBoolean.optional(),
      /** Switch 与正文 ResultView 共享状态的 key（= queryId 字符串） */
      viewSwitchKey: z.string().optional(),
      collapsible: CommonSchemas.DynamicBoolean.optional(),
      defaultCollapsed: CommonSchemas.DynamicBoolean.optional(),
      actions: z.array(z.object({ label: z.string().optional(), action: z.string().optional() })).optional(),
      errorText: CommonSchemas.DynamicString.optional(),
      child: z.string().optional(),
    }),
  },
  ({ props, buildChild, metadata }) => {
    const { onNodeAction } = useContext(WorkflowActionsContext);
    const [collapsed, setCollapsed] = useState(props.defaultCollapsed === true);
    const collapsible = props.collapsible === true;
    const isCollapsed = collapsible && collapsed;
    const actions = (props.actions as NodeAction[] | undefined) || [];
    const nodeId = (metadata as any)?.id;
    const viewSwitchKey = props.viewSwitchKey;

    const handleAction = (action?: string) => {
      if (!action) {
        return;
      }
      if (action.startsWith('tab:')) {
        // 展开节点定位目标 Tab（如 LLM解析S2SQL）
        setCollapsed(false);
        return;
      }
      onNodeAction?.(action, nodeId);
    };

    return (
      <Card
        size="small"
        className="a2ui-workflow-node"
        title={
          <Space size={6}>
            {NODE_ICONS[props.icon || ''] ?? null}
            <span style={{ fontWeight: 600 }}>{props.title}</span>
            {props.costMs != null && (
              <Typography.Text type="secondary" style={{ fontSize: 12, fontWeight: 400 }}>
                {`（耗时: ${props.costMs} ms）`}
              </Typography.Text>
            )}
          </Space>
        }
        extra={
          <Space size={4}>
            {props.viewSwitch === true && (
              <ViewSwitchExtra value={viewSwitchKey} />
            )}
            {actions.map(item => (
              <Button
                key={item.action}
                size="small"
                type="link"
                className="a2ui-workflow-node-action"
                data-action={item.action}
                onClick={() => handleAction(item.action)}
              >
                {item.label}
              </Button>
            ))}
            {collapsible && (
              <Button
                size="small"
                className="a2ui-workflow-node-toggle"
                onClick={() => setCollapsed(value => !value)}
              >
                {isCollapsed ? '展开' : '收起'}
              </Button>
            )}
          </Space>
        }
        styles={{ body: isCollapsed ? { display: 'none' } : {} }}
      >
        {props.errorText ? (
          <Typography.Text
            type="danger"
            className="a2ui-workflow-node-error"
            style={{ display: 'block', marginBottom: 8, whiteSpace: 'pre-wrap' }}
          >
            {props.errorText}
          </Typography.Text>
        ) : null}
        {props.child ? buildChild(props.child) : null}
      </Card>
    );
  }
);

/** 节点标题行右侧的 图表/数据 Switch（与原型 v6 ChartDataSwitch 对齐：Switch + 「表格」文案） */
const ViewSwitchExtra: React.FC<{ value?: string }> = ({ value }) => {
  const [isTable, setIsTable] = useViewMode(value);
  return (
    <Space size={6} className="a2ui-view-switch">
      <Switch
        size="small"
        className="a2ui-result-view-switch"
        checked={isTable}
        onChange={setIsTable}
      />
      <Typography.Text style={{ fontSize: 13 }}>表格</Typography.Text>
    </Space>
  );
};

/** IntentSummary 展示组件（独立导出便于单测）：数据集 / 查询模式 / 指标 / 下钻维度 */
export const IntentSummaryView: React.FC<{
  dataSet?: string;
  queryMode?: string;
  metrics?: string[];
  dimensions?: string[];
}> = ({ dataSet, queryMode, metrics, dimensions }) => (
  <Space wrap size={12} className="a2ui-intent-summary">
    <InfoChip label="数据集" values={dataSet ? [dataSet] : []} />
    <InfoChip label="查询模式" values={queryMode ? [queryMode] : []} color="cyan" />
    {/* 一个标签后跟多个指标值 tag，不再每个指标各带一个"指标:"标签 */}
    <InfoChip label="指标" values={metrics} color="green" />
    {/* 下钻维度同样只渲染一个标签后跟多个维度值 */}
    <InfoChip label="下钻维度" values={dimensions} color="purple" />
  </Space>
);

/** IntentSummary：意图解析首行 chips（数据集 / 查询模式 / 指标 / 下钻维度） */
export const IntentSummaryComponent = createComponentImplementation(
  {
    name: 'IntentSummary',
    schema: z.object({
      dataSet: CommonSchemas.DynamicString.optional(),
      queryMode: CommonSchemas.DynamicString.optional(),
      metrics: CommonSchemas.DynamicValue.optional(),
      dimensions: CommonSchemas.DynamicValue.optional(),
    }),
  },
  ({ props }) => (
    <IntentSummaryView
      dataSet={props.dataSet as string | undefined}
      queryMode={props.queryMode as string | undefined}
      metrics={props.metrics as string[] | undefined}
      dimensions={props.dimensions as string[] | undefined}
    />
  )
);

/** 带标签的值 chip：一个 label 后跟多个值 tag（values 全空时整组不渲染） */
const InfoChip: React.FC<{ label?: string; values?: string[]; color?: string }> = ({
  label,
  values,
  color,
}) => {
  const items = (values || []).filter(item => typeof item === 'string' && item.length > 0);
  if (items.length === 0) {
    return null;
  }
  return (
    <Space size={4} className="a2ui-info-chip">
      <Typography.Text type="secondary">{label}：</Typography.Text>
      {items.map(item => (
        <Tag key={item} color={color || 'geekblue'} style={{ marginRight: 0 }}>
          {item}
        </Tag>
      ))}
    </Space>
  );
};

const DATE_SHORTCUTS = [
  { label: '近7天', days: 7 },
  { label: '近30天', days: 30 },
  { label: '近60天', days: 60 },
  { label: '近90天', days: 90 },
];

const toDayjs = (value?: string) => (value ? dayjs(value) : undefined);

/** QueryFilterRow 展示组件（独立导出便于单测）：仅当确实存在筛选条件（日期区间）时渲染整行 */
export const QueryFilterRowView: React.FC<{
  dateInfo?: { startDate?: string; endDate?: string };
  onRequery?: (range?: { startDate: string; endDate: string }) => void;
  requeryLoading?: boolean;
}> = ({ dateInfo, onRequery, requeryLoading }) => {
  const range = (dateInfo || {}) || {};
  const startDate = range.startDate;
  const endDate = range.endDate;
  // 无筛选条件（无日期区间/空区间）时整行不渲染，不再常显空「筛选条件」行
  const hasFilter = Boolean(startDate || endDate);
  const [picked, setPicked] = useState<[Dayjs | undefined, Dayjs | undefined]>([
    toDayjs(startDate),
    toDayjs(endDate),
  ]);
  // 重新查询/切换候选后服务端会以新 dateInfo 原地刷新组件：props 变化时同步本地选择，
  // 避免复用旧状态（重渲染后仍显示旧日期区间）
  const dateInfoKey = `${startDate ?? ''}~${endDate ?? ''}`;
  useEffect(() => {
    setPicked([toDayjs(startDate), toDayjs(endDate)]);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [dateInfoKey]);
  if (!hasFilter) {
    return null;
  }
  return (
    <Space wrap size={8} className="a2ui-query-filter-row">
      <Typography.Text type="secondary">筛选条件：</Typography.Text>
      <DatePicker.RangePicker
        size="small"
        value={picked as any}
        onChange={value => setPicked([value?.[0] ?? undefined, value?.[1] ?? undefined])}
        allowClear={false}
      />
      <Button
        size="small"
        className="a2ui-query-filter-requery"
        icon={<SearchOutlined />}
        loading={requeryLoading}
        onClick={() =>
          onRequery?.(
            picked?.[0] && picked?.[1]
              ? {
                  startDate: picked[0].format('YYYY-MM-DD'),
                  endDate: picked[1].format('YYYY-MM-DD'),
                }
              : undefined
          )
        }
      >
        重新查询
      </Button>
    </Space>
  );
};

/** QueryFilterRow：意图解析第二行筛选条件（日期范围）+ 重新查询 */
export const QueryFilterRowComponent = createComponentImplementation(
  {
    name: 'QueryFilterRow',
    schema: z.object({
      queryText: CommonSchemas.DynamicString.optional(),
      dateInfo: CommonSchemas.DynamicValue.optional(),
    }),
  },
  ({ props }) => {
    const { onRequery, requeryLoading } = useContext(WorkflowActionsContext);
    const dateInfo = (props.dateInfo as { startDate?: string; endDate?: string } | undefined) || {};
    return (
      <QueryFilterRowView
        dateInfo={dateInfo}
        onRequery={onRequery}
        requeryLoading={requeryLoading}
      />
    );
  }
);

/** SchemaMap：SQL 生成节点「Schema映射」Tab（指标/维度/数据集与来源） */
export const SchemaMapComponent = createComponentImplementation(
  {
    name: 'SchemaMap',
    schema: z.object({
      rows: CommonSchemas.DynamicValue.optional(),
    }),
  },
  ({ props }) => {
    const rows = (props.rows as { type?: string; name?: string; bizName?: string; source?: string }[] | undefined) || [];
    return (
      <AntTable
        className="a2ui-schema-map"
        size="small"
        pagination={false}
        dataSource={rows.map((row, index) => ({ ...row, key: index }))}
        columns={[
          { title: '类型', dataIndex: 'type', width: 80 },
          { title: '名称', dataIndex: 'name', width: 140 },
          { title: 'bizName', dataIndex: 'bizName', width: 160 },
          { title: '来源', dataIndex: 'source' },
        ]}
        locale={{ emptyText: '无映射信息' }}
      />
    );
  }
);

/** FewShotList：SQL 生成节点「Few-shot示例」Tab（示例问题 + SQL） */
export const FewShotListComponent = createComponentImplementation(
  {
    name: 'FewShotList',
    schema: z.object({
      examples: CommonSchemas.DynamicValue.optional(),
    }),
  },
  ({ props }) => {
    const examples = (props.examples as { question?: string; sql?: string }[] | undefined) || [];
    if (examples.length === 0) {
      return <Typography.Text type="secondary">无 Few-shot 示例</Typography.Text>;
    }
    return (
      <div className="a2ui-fewshot-list">
        {examples.map((example, index) => (
          <div key={index} style={{ marginBottom: 12 }}>
            <Typography.Text strong>示例问题：</Typography.Text>
            {example.question}
            <pre
              className="a2ui-fewshot-sql"
              style={{
                background: '#f6f6f6',
                padding: 8,
                borderRadius: 6,
                fontSize: 12,
                whiteSpace: 'pre-wrap',
                margin: '4px 0 0',
              }}
            >
              {example.sql}
            </pre>
          </div>
        ))}
      </div>
    );
  }
);

type ResultViewColumn = { name?: string; type?: string; bizName?: string; showType?: string };

/**
 * 图表/数据 Switch 状态跨组件共享：Switch 渲染在数据查询节点标题行右侧（WorkflowNode extra，
 * 与原型 v6 对齐），正文 ResultView 通过本 store 订阅同一状态（key = viewSwitchKey = queryId）。
 */
const viewModeState = new Map<string, boolean>();
const viewModeListeners = new Map<string, Set<() => void>>();

const useViewMode = (
  key?: string | number
): [boolean, (value: boolean) => void] => {
  const storeKey = key == null ? null : String(key);
  const [isTable, setIsTable] = useState(
    (storeKey && viewModeState.get(storeKey)) || false
  );
  useEffect(() => {
    if (!storeKey) {
      return;
    }
    const listener = () => setIsTable(viewModeState.get(storeKey) || false);
    listener();
    const listeners = viewModeListeners.get(storeKey) || new Set();
    listeners.add(listener);
    viewModeListeners.set(storeKey, listeners);
    return () => {
      listeners.delete(listener);
      if (listeners.size === 0) {
        viewModeListeners.delete(storeKey);
        viewModeState.delete(storeKey);
      }
    };
  }, [storeKey]);
  const setMode = useCallback(
    (value: boolean) => {
      if (!storeKey) {
        return;
      }
      viewModeState.set(storeKey, value);
      viewModeListeners.get(storeKey)?.forEach(fn => fn());
    },
    [storeKey]
  );
  return [isTable, setMode];
};

const CHART_TYPE_OPTIONS = [
  { value: 'line', label: '折线图' },
  { value: 'bar', label: '柱状图' },
  { value: 'pie', label: '饼图' },
];

/** 执行失败错误面板（红色错误 + 再试一次）；与加载态互斥，失败时不渲染"数据查询中…" */
export const ResultErrorPanel: React.FC<{ errorText?: string; onRetry?: () => void }> = ({
  errorText,
  onRetry,
}) =>
  errorText ? (
    <div
      className="a2ui-result-view-error"
      style={{
        background: '#fff2f0',
        border: '1px solid #ffccc7',
        borderRadius: 6,
        padding: '8px 12px',
        marginBottom: 8,
        display: 'flex',
        justifyContent: 'space-between',
        alignItems: 'center',
        gap: 12,
      }}
    >
      <Typography.Text type="danger" style={{ whiteSpace: 'pre-wrap' }}>
        {errorText}
      </Typography.Text>
      <Button size="small" className="a2ui-result-retry" onClick={() => onRetry?.()}>
        再试一次
      </Button>
    </div>
  ) : null;

/** rows 为空时的正文占位：执行失败（errorText）时不显示"数据查询中…"假加载态 */
export const emptyResultPlaceholder = (errorText?: string): React.ReactNode =>
  errorText ? null : <Typography.Text type="secondary">数据查询中…</Typography.Text>;

/** ResultView：数据查询节点内容（图表/表格 Switch 二选一，默认图表） */
export const ResultViewComponent = createComponentImplementation(
  {
    name: 'ResultView',
    schema: z.object({
      queryId: z.number().optional(),
      question: CommonSchemas.DynamicString.optional(),
      chartType: CommonSchemas.DynamicString.optional(),
      columns: CommonSchemas.DynamicValue.optional(),
      rows: CommonSchemas.DynamicValue.optional(),
      errorText: CommonSchemas.DynamicString.optional(),
      /** 与节点标题行 Switch 共享状态（历史旧消息无此字段时回退本地状态） */
      viewSwitchKey: z.string().optional(),
    }),
  },
  ({ props }) => {
    const { onRequery } = useContext(WorkflowActionsContext);
    const columns = (props.columns as ResultViewColumn[] | undefined) || [];
    const rows = (props.rows as Record<string, any>[] | undefined) || [];
    const chartRef = useRef<HTMLDivElement>(null);
    // 图表/数据 Switch 状态在节点标题行（WorkflowNode extra）；历史旧消息无 viewSwitchKey 时回退本地
    const [isTableLocal, setIsTableLocal] = useState(false);
    const useStore = typeof props.viewSwitchKey === 'string';
    const [isTableStore, setIsTableStore] = useViewMode(
      useStore ? props.viewSwitchKey : undefined
    );
    const isTable = useStore ? isTableStore : isTableLocal;
    const setIsTable = useStore ? setIsTableStore : setIsTableLocal;
    const [chartType, setChartType] = useState<string>(
      typeof props.chartType === 'string' && props.chartType !== 'table' ? props.chartType : 'bar'
    );
    // 后端推荐图表类型到达后同步（不做假动画，数据驱动）
    useEffect(() => {
      if (typeof props.chartType === 'string' && props.chartType !== 'table') {
        setChartType(props.chartType);
      }
    }, [props.chartType]);
    // 日期快捷范围高亮（原型 v6：默认「近7天」，点击后切换高亮并重查）
    const [activeShortcut, setActiveShortcut] = useState('近7天');

    const data = toMsgData(props.queryId, columns, rows);
    const typed = typedColumns(columns);
    const metricField = typed.find(column => column.showType === 'NUMBER');
    const dateField = columns.find(
      column =>
        column.showType === 'DATE' ||
        (rows.length > 0 &&
          rows.every(row => /^\d{4}-\d{2}-\d{2}/.test(String(row[column.bizName || ''] ?? ''))))
    );
    const categoryField = typed.find(
      column => column.showType === 'CATEGORY' && column.bizName !== dateField?.bizName
    );

    const exportData = () => {
      if (rows.length === 0) {
        message.error('该条消息暂不支持该操作');
        return;
      }
      exportCsvFile(
        rows.map(row =>
          columns.reduce(
            (result, column) => {
              result[column.name || column.bizName || ''] = row[column.bizName || ''];
              return result;
            },
            {} as Record<string, any>
          )
        )
      );
    };

    const exportImage = () => {
      const dom = chartRef.current?.querySelector('[_echarts_instance_]') as any;
      const instance = dom ? echarts.getInstanceByDom(dom) : undefined;
      const url = instance?.getDataURL({ pixelRatio: 2, backgroundColor: '#fff' });
      if (!url) {
        message.error('该条消息暂不支持该操作');
        return;
      }
      const link = document.createElement('a');
      link.href = url;
      link.download = `supersonic-chart-${props.queryId ?? ''}.png`;
      link.click();
    };

    const errorText = typeof props.errorText === 'string' ? props.errorText : '';
    const chartBody = (() => {
      // 执行失败：错误面板已在正文顶部渲染，不再叠加"数据查询中…"假加载态
      if (rows.length === 0) {
        return emptyResultPlaceholder(errorText);
      }
      if (chartType === 'pie' && metricField) {
        return (
          <Pie
            data={data}
            question=""
            loading={false}
            metricField={metricField}
            categoryField={categoryField}
          />
        );
      }
      if (chartType === 'line' && metricField) {
        return (
          <div ref={chartRef}>
            <MetricTrendChart
              dateColumnName={dateField?.bizName || ''}
              categoryColumnName=""
              metricField={metricField}
              resultList={rows}
              chartType="line"
            />
          </div>
        );
      }
      if (metricField) {
        return (
          <div ref={chartRef}>
            <Bar data={data} question="" loading={false} metricField={metricField} />
          </div>
        );
      }
      return <Typography.Text type="secondary">暂无图表数据</Typography.Text>;
    })();

    const exportButtons = (extra?: React.ReactNode) => (
      <Space style={{ marginTop: 8 }}>
        <Button size="small" icon={<DownloadOutlined />} className="a2ui-export-data" disabled={!!errorText} onClick={exportData}>
          导出数据
        </Button>
        <Button size="small" icon={<DownloadOutlined />} className="a2ui-export-image" disabled={!!errorText} onClick={exportImage}>
          导出图片
        </Button>
        {extra}
      </Space>
    );
    return (
      <div className="a2ui-result-view">
        <ResultErrorPanel errorText={errorText} onRetry={() => onRequery?.()} />
        {isTable ? (
          // 数据视图：问题标题 + 表格 + 导出数据/导出图片（原型 v6 对齐，无图表）
          <div className="a2ui-result-view-table">
            <div style={{ fontWeight: 600, fontSize: 15, margin: '4px 0 12px' }}>{props.question}</div>
            <Table data={data} question="" />
            {exportButtons()}
          </div>
        ) : (
          // 图表视图：内层灰底卡片，问题标题 + 日期快捷范围行 + 右上角图表类型下拉 + 图表（原型 v6 对齐，无导出按钮）
          <div
            className="a2ui-result-view-chart"
            style={{ background: '#f7f8fa', borderRadius: 8, padding: 16 }}
          >
            <div style={{ fontWeight: 600, fontSize: 15, marginBottom: 12 }}>{props.question}</div>
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                marginBottom: 8,
              }}
            >
              <Space split={<span style={{ color: '#ddd' }}>|</span>} size={12}>
                {DATE_SHORTCUTS.map(item => (
                  <a
                    key={item.label}
                    className="a2ui-date-shortcut"
                    data-shortcut={item.label}
                    style={{
                      color: activeShortcut === item.label ? '#1677ff' : '#333',
                      fontWeight: activeShortcut === item.label ? 600 : 400,
                    }}
                    onClick={() => {
                      setActiveShortcut(item.label);
                      onRequery?.({
                        startDate: dayjs().subtract(item.days, 'day').format('YYYY-MM-DD'),
                        endDate: dayjs().format('YYYY-MM-DD'),
                      });
                    }}
                  >
                    {item.label}
                  </a>
                ))}
              </Space>
              <Select
                size="small"
                variant="borderless"
                className="a2ui-result-view-charttype"
                value={chartType}
                onChange={setChartType}
                style={{ minWidth: 96, fontWeight: 500 }}
                popupMatchSelectWidth={false}
                options={CHART_TYPE_OPTIONS}
              />
            </div>
            {chartBody}
          </div>
        )}
      </div>
    );
  }
);

/**
 * supersonic:chat 扩展目录：全量 basic catalog（Web Component 实现）+ 本文件 React 实现。
 * 注意：不能用 basicCatalog.derive() 混入 React 实现——element 实现与 React 实现混编时
 * @a2ui/react 的节点解析会失败（root 为空），必须用 Catalog 构造器显式建目录。
 */
export const supersonicChatCatalog: Catalog<any> = new Catalog(
  A2UI_CATALOG_ID,
  '1.0',
  [
    ...Array.from(basicCatalog.components.values()),
    ChartComponent,
    TableComponent,
    MetricCardComponent,
    CandidateSelectorComponent,
    RecallInfoComponent,
    SqlViewComponent,
    WorkflowNodeComponent,
    ThinkingProcessComponent,
    IntentSummaryComponent,
    QueryFilterRowComponent,
    SchemaMapComponent,
    FewShotListComponent,
    ResultViewComponent,
  ],
  Array.from(basicCatalog.functions.values())
);
