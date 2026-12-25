/**
 * ⚠️ PROTOTYPE v2 —— 一次性原型，仅用于 owner 评审问答卡片布局，禁止合入主干业务逻辑。
 *
 * v2 变化（owner 反馈）：
 * - 意图解析首行：数据集 / 查询模式 / 指标 / 下钻维度 chip + 筛选条件行
 * - SQL 生成：标题带耗时，默认折叠，Tab = Schema映射 / Few-shot示例 / LLM解析S2SQL / 修正S2SQL / 最终执行SQL + 导出日志
 * - 数据查询：标题带耗时；多行场景图表+表格同屏，图表右下角图表类型下拉（折线/柱状/饼图/表格）
 * - ▶ 播放：演示卡按节点逐行流式动画（模拟 AG-UI TOOL_CALL/STATE 事件），状态面板同步打印
 *
 * 复用现有组件（chat-sdk 源码直引）：Bar / Pie / Table / MetricCard；折线图为原型内临时 echarts 实现。
 * 全部 mock 数据，不连后端、无持久化。
 */
import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  Button,
  Card,
  DatePicker,
  Input,
  Select,
  Space,
  Switch,
  Table as AntTable,
  Tabs,
  Tag,
  Typography,
  message,
} from 'antd';
import {
  CloseCircleOutlined,
  CopyOutlined,
  DatabaseOutlined,
  DownloadOutlined,
  FileSearchOutlined,
  PlayCircleOutlined,
  SearchOutlined,
  ThunderboltOutlined,
} from '@ant-design/icons';
// ⚠️ PROTOTYPE：直接相对引用 chat-sdk 源码（umi alias 亦把 supersonic-chat-sdk 指到该目录）
import Bar from '../../../../../chat-sdk/src/components/ChatMsg/Bar';
import Pie from '../../../../../chat-sdk/src/components/ChatMsg/Pie';
import ChatTable from '../../../../../chat-sdk/src/components/ChatMsg/Table';
import MetricCard from '../../../../../chat-sdk/src/components/ChatMsg/MetricCard';
import * as echarts from 'echarts';
import moment from 'moment';
import { ColumnType } from '../../../../../chat-sdk/src/common/type';

const { RangePicker } = DatePicker;
const { TextArea } = Input;
const { Text, Title } = Typography;

// ---------- 状态面板（原型专用：实时打印节点/行/Tab 与模拟事件） ----------
type StateLog = { time: string; card: string; node: string; detail: string };

const StatusPanel: React.FC<{ logs: StateLog[] }> = ({ logs }) => (
  <Card
    size="small"
    title="状态面板（模拟 AG-UI TOOL_CALL / STATE 事件）"
    style={{
      position: 'fixed',
      top: 16,
      right: 16,
      width: 460,
      maxHeight: 420,
      overflow: 'auto',
      zIndex: 1000,
      boxShadow: '0 2px 8px rgba(0,0,0,0.15)',
    }}
  >
    {logs.length === 0 && (
      <Text type="secondary">点击「▶ 播放」或切换 Tab / 折叠节点后，这里会实时打印状态。</Text>
    )}
    {logs.map((item, index) => (
      <div key={index} style={{ fontSize: 12, lineHeight: '20px' }}>
        <Text type="secondary">[{item.time}]</Text> <Tag>{item.card}</Tag>
        <Tag color="blue">{item.node}</Tag> {item.detail}
      </div>
    ))}
  </Card>
);

const useStatusPanel = () => {
  const [logs, setLogs] = useState<StateLog[]>([]);
  const log = (card: string, node: string, detail: string) => {
    setLogs(prev => [{ time: moment().format('HH:mm:ss.SSS'), card, node, detail }, ...prev].slice(0, 60));
  };
  return { logs, log };
};

// ---------- mock 数据 ----------
const makeColumns = (...cols: { name: string; bizName: string; showType: string; type?: string }[]) =>
  cols.map(col => ({ authorized: true, type: col.type || col.showType, ...col })) as ColumnType[];

const makeMsgData = (queryColumns: ColumnType[], queryResults: any[]) =>
  ({
    queryMode: 'LLM_S2SQL',
    queryColumns,
    queryResults,
    chatContext: { id: 1 },
    entityInfo: {},
    aggregateInfo: {},
  }) as any;

// 场景 A：单值
const singleData = makeMsgData(
  makeColumns({ name: '探测金额', bizName: 'probe_amount', showType: 'NUMBER' }),
  [{ probe_amount: 1000 }]
);

// 场景 B：多行（7 家公司）
const companyColumns = makeColumns(
  { name: '公司名称', bizName: 'company', showType: 'CATEGORY' },
  { name: '探测金额', bizName: 'probe_amount', showType: 'NUMBER' }
);
const companyRows = [
  { company: '阿里巴巴', probe_amount: 5200 },
  { company: '腾讯', probe_amount: 4300 },
  { company: '字节跳动', probe_amount: 3900 },
  { company: '美团', probe_amount: 3100 },
  { company: '京东', probe_amount: 2600 },
  { company: '拼多多', probe_amount: 2100 },
  { company: '百度', probe_amount: 1000 },
];
// 场景 C：时间序列
const trendColumns = makeColumns(
  { name: '日期', bizName: 'date', showType: 'DATE', type: 'DATE' },
  { name: '探测金额', bizName: 'probe_amount', showType: 'NUMBER' }
);
const trendRows = Array.from({ length: 14 }).map((_, i) => ({
  date: moment('2025-01-01').add(i, 'days').format('YYYY-MM-DD'),
  probe_amount: 800 + Math.round(Math.sin(i / 2) * 300) + i * 30,
}));

// ---------- SQL / Schema / Few-shot 文案 mock ----------
const SCHEMA_ROWS = [
  { key: 1, type: '数据集', name: '探测记录', bizName: 'probe_record', source: '语义层模型（mock）' },
  { key: 2, type: '指标', name: '探测金额', bizName: 'probe_amount', source: '模型「探测记录」度量（mock）' },
  { key: 3, type: '维度', name: '公司名称', bizName: 'company', source: '模型「探测记录」维度（mock）' },
  { key: 4, type: '维度', name: '日期', bizName: 'date', source: '模型「探测记录」时间维度（mock）' },
];

const FEWSHOT_ROWS = [
  {
    key: 1,
    question: '各公司名称的探测金额是多少（mock 示例）',
    sql: "SELECT company, SUM(probe_amount) FROM probe_record GROUP BY company",
  },
  {
    key: 2,
    question: '最近一周每天的探测金额趋势（mock 示例）',
    sql: "SELECT date, SUM(probe_amount) FROM probe_record WHERE date >= '2025-01-01' GROUP BY date ORDER BY date",
  },
];

const LLM_S2SQL = `#LLM 解析 S2SQL（mock）
数据中心 = 数据集「探测记录」
指标: 探测金额(probe_amount)
维度: 公司名称(company)
筛选: 日期范围 = 2025-01-01 ~ 2025-01-31`;

const CORRECTED_S2SQL = `#修正 S2SQL（mock，可编辑）
with company_probe as (
  select company, sum(probe_amount) as probe_amount
  from probe_record
  where date >= '2025-01-01' and date <= '2025-01-31'
  group by company
)
select company, probe_amount from company_probe order by probe_amount desc`;

const FINAL_SQL = `#最终执行 SQL（mock）
SELECT company, SUM(probe_amount) AS probe_amount
FROM probe_record
WHERE date BETWEEN '2025-01-01' AND '2025-01-31'
GROUP BY company
ORDER BY probe_amount DESC`;

const SQL_TAB_META: Record<string, string> = {
  schema: 'Schema映射',
  fewshot: 'Few-shot示例',
  llmS2sql: 'LLM解析S2SQL',
  correctedS2sql: '修正S2SQL',
  finalSql: '最终执行SQL',
};

const RECALL_METRICS = ['探测金额 (probe_amount)'];
const RECALL_DIMENSIONS = ['公司名称 (company)', '日期 (date)'];

// ---------- 通用小组件 ----------
const InfoChip: React.FC<{ label: string; value: string; color?: string }> = ({ label, value, color }) => (
  <Space size={4}>
    <Text type="secondary">{label}：</Text>
    <Tag color={color || 'geekblue'} style={{ marginRight: 0 }}>
      {value}
    </Tag>
  </Space>
);

const CopyButton: React.FC<{ text: string; name: string; onCopied?: () => void }> = ({ text, name, onCopied }) => (
  <Button
    size="small"
    icon={<CopyOutlined />}
    onClick={() => {
      navigator.clipboard?.writeText(text).catch(() => {});
      message.success(`已复制${name}`);
      onCopied?.();
    }}
  >
    复制
  </Button>
);

const CodeBlock: React.FC<{ text: string; name: string; onCopied?: () => void }> = ({ text, name, onCopied }) => (
  <div>
    <div style={{ textAlign: 'right', marginBottom: 8 }}>
      <CopyButton text={text} name={name} onCopied={onCopied} />
    </div>
    <pre
      style={{
        background: '#f6f6f6',
        padding: 12,
        borderRadius: 6,
        fontSize: 12,
        whiteSpace: 'pre-wrap',
        maxHeight: 300,
        overflow: 'auto',
      }}
    >
      {text}
    </pre>
  </div>
);

// ---------- 节点 1：意图解析 ----------
export type IntentInfo = {
  dataSet: string;
  queryMode: string;
  metrics: string[];
  drillDimensions: string[];
};

const IntentNode: React.FC<{
  card: string;
  log: (node: string, detail: string) => void;
  info: IntentInfo;
  visibleLines?: number; // 动画用：1=只显示首行，2=全部，undefined=静态全显
  highlightLine?: number;
}> = ({ card, log, info, visibleLines, highlightLine }) => {
  const [range, setRange] = useState<any>([moment('2025-01-01'), moment('2025-01-31')]);
  const lineStyle = (line: number) => ({
    display: visibleLines === undefined || visibleLines >= line ? undefined : 'none',
    background: highlightLine === line ? '#e6f4ff' : undefined,
    padding: highlightLine === line ? '2px 4px' : undefined,
    borderRadius: 4,
    transition: 'background 0.3s',
  });
  return (
    <Card
      size="small"
      title={
        <Space>
          <FileSearchOutlined style={{ color: '#1677ff' }} />
          意图解析
        </Space>
      }
      style={{ marginBottom: 12 }}
    >
      <Space wrap size={12} style={{ ...lineStyle(1), marginBottom: 12 }}>
        <DatabaseOutlined />
        <InfoChip label="数据集" value={info.dataSet} />
        <InfoChip label="查询模式" value={info.queryMode} color="cyan" />
        {info.metrics.map(m => (
          <InfoChip key={m} label="指标" value={m} color="green" />
        ))}
        {info.drillDimensions.map(d => (
          <InfoChip key={d} label="下钻维度" value={d} color="purple" />
        ))}
      </Space>
      <Space wrap style={{ ...lineStyle(2), marginBottom: 12 }}>
        <Text>筛选条件：</Text>
        <RangePicker value={range} onChange={v => setRange(v)} />
        <Button
          size="small"
          icon={<SearchOutlined />}
          onClick={() =>
            log(
              '意图解析',
              `点击「重新查询」，日期范围 ${range?.[0]?.format('YYYY-MM-DD')} ~ ${range?.[1]?.format('YYYY-MM-DD')}`
            )
          }
        >
          重新查询
        </Button>
      </Space>
      <Tabs
        size="small"
        items={[
          {
            key: 'recall',
            label: '召回信息',
            children: (
              <div>
                <div style={{ marginBottom: 6 }}>
                  <Text type="secondary">命中指标：</Text>
                  {RECALL_METRICS.map(m => (
                    <Tag key={m} color="green">
                      {m}
                    </Tag>
                  ))}
                </div>
                <div>
                  <Text type="secondary">命中维度：</Text>
                  {RECALL_DIMENSIONS.map(d => (
                    <Tag key={d} color="purple">
                      {d}
                    </Tag>
                  ))}
                </div>
              </div>
            ),
          },
        ]}
        onChange={key => log('意图解析', `切换到 Tab「召回信息」`)}
      />
    </Card>
  );
};

// ---------- 节点 2：SQL 生成（默认折叠，带耗时） ----------
const SqlNode: React.FC<{
  card: string;
  log: (node: string, detail: string) => void;
  costMs?: number;
  forceOpen?: boolean;
  activeTab?: string; // 动画用：外部控制高亮的 Tab
}> = ({ card, log, costMs = 71, forceOpen, activeTab }) => {
  const [open, setOpen] = useState(false);
  const [corrected, setCorrected] = useState(CORRECTED_S2SQL);
  const [tab, setTab] = useState('schema');
  const node = 'SQL 生成';
  const isOpen = forceOpen !== undefined ? forceOpen : open;
  const currentTab = activeTab || tab;

  const toggle = (next: boolean) => {
    setOpen(next);
    log(node, next ? '展开 SQL 生成节点' : '折叠 SQL 生成节点');
  };

  const sqlTabs = [
    {
      key: 'schema',
      label: 'Schema映射',
      children: (
        <AntTable
          size="small"
          pagination={false}
          dataSource={SCHEMA_ROWS}
          columns={[
            { title: '类型', dataIndex: 'type', width: 80 },
            { title: '名称', dataIndex: 'name', width: 120 },
            { title: 'bizName', dataIndex: 'bizName', width: 140 },
            { title: '来源', dataIndex: 'source' },
          ]}
        />
      ),
    },
    {
      key: 'fewshot',
      label: 'Few-shot示例',
      children: (
        <div>
          {FEWSHOT_ROWS.map(row => (
            <div key={row.key} style={{ marginBottom: 12 }}>
              <Text strong>示例问题：</Text>
              {row.question}
              <pre
                style={{
                  background: '#f6f6f6',
                  padding: 8,
                  borderRadius: 6,
                  fontSize: 12,
                  whiteSpace: 'pre-wrap',
                  margin: '4px 0 0',
                }}
              >
                {row.sql}
              </pre>
            </div>
          ))}
        </div>
      ),
    },
    {
      key: 'llmS2sql',
      label: 'LLM解析S2SQL',
      children: <CodeBlock text={LLM_S2SQL} name="LLM解析S2SQL" onCopied={() => log(node, '复制 LLM解析S2SQL')} />,
    },
    {
      key: 'correctedS2sql',
      label: '修正S2SQL',
      children: (
        <div>
          <TextArea
            rows={8}
            value={corrected}
            onChange={e => setCorrected(e.target.value)}
            style={{ marginBottom: 8, fontFamily: 'monospace', fontSize: 12 }}
          />
          <Space>
            <Button
              size="small"
              type="primary"
              onClick={() => log(node, '点击「重新执行」，修正S2SQL 已编辑（mock，无实际执行）')}
            >
              重新执行
            </Button>
            <CopyButton text={corrected} name="修正S2SQL" onCopied={() => log(node, '复制 修正S2SQL')} />
          </Space>
        </div>
      ),
    },
    {
      key: 'finalSql',
      label: '最终执行SQL',
      children: <CodeBlock text={FINAL_SQL} name="最终执行SQL" onCopied={() => log(node, '复制 最终执行SQL')} />,
    },
  ];

  return (
    <Card
      size="small"
      title={
        <Space>
          <ThunderboltOutlined style={{ color: '#faad14' }} />
          {`SQL生成（耗时: ${costMs}ms）`}
        </Space>
      }
      extra={
        <Space size="small">
          <Button
            size="small"
            type="link"
            onClick={() => log(node, '点击「导出日志」按钮（mock，无实际动作）')}
          >
            导出日志
          </Button>
          {forceOpen === undefined && (
            <Button size="small" onClick={() => toggle(!open)}>
              {open ? '收起' : '展开'}
            </Button>
          )}
        </Space>
      }
      style={{ marginBottom: 12 }}
      styles={{ body: isOpen ? {} : { display: 'none' } }}
    >
      <Tabs
        size="small"
        activeKey={currentTab}
        items={sqlTabs}
        onChange={key => {
          setTab(key);
          log(node, `切换到 Tab「${SQL_TAB_META[key] || key}」`);
        }}
      />
    </Card>
  );
};

// ---------- 折线图（原型内临时 echarts 实现） ----------
const LineChart: React.FC<{ columns: ColumnType[]; rows: any[]; animate?: boolean }> = ({
  columns,
  rows,
  animate,
}) => {
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!ref.current) return;
    const dateCol = columns.find(c => c.showType === 'DATE' || c.showType === 'CATEGORY');
    const metricCol = columns.find(c => c.showType === 'NUMBER');
    const chart = echarts.init(ref.current);
    chart.setOption({
      tooltip: { trigger: 'axis' },
      xAxis: { type: 'category', data: rows.map(r => r[dateCol!.bizName]) },
      yAxis: { type: 'value' },
      series: [
        {
          type: 'line',
          name: metricCol?.name,
          data: rows.map(r => r[metricCol!.bizName]),
          smooth: true,
          animationDuration: animate ? 1200 : 300,
          animationDurationUpdate: 300,
        },
      ],
      grid: { left: 60, right: 20, top: 30, bottom: 40 },
    });
    const onResize = () => chart.resize();
    window.addEventListener('resize', onResize);
    return () => {
      window.removeEventListener('resize', onResize);
      chart.dispose();
    };
  }, [columns, rows, animate]);
  return <div ref={ref} style={{ width: '100%', height: 360 }} />;
};

// ---------- 图表类型下拉（图表视图内部右上角，与原版对齐） ----------
export type ChartType = 'line' | 'bar' | 'pie';

const CHART_TYPE_LABEL: Record<ChartType, string> = {
  line: '折线图',
  bar: '柱状图',
  pie: '饼图',
};

const ChartTypeSelect: React.FC<{
  value: ChartType;
  onChange: (t: ChartType) => void;
}> = ({ value, onChange }) => (
  <Select
    size="small"
    variant="borderless"
    value={value}
    onChange={onChange}
    style={{ minWidth: 96, fontWeight: 500 }}
    popupMatchSelectWidth={false}
    options={(Object.keys(CHART_TYPE_LABEL) as ChartType[]).map(t => ({ value: t, label: CHART_TYPE_LABEL[t] }))}
  />
);

// ---------- 图表/数据 二选一 Switch（右上角，与原版对齐） ----------
const ChartDataSwitch: React.FC<{ isTable: boolean; onChange: (v: boolean) => void }> = ({ isTable, onChange }) => (
  <Space size={6}>
    <Switch size="small" checked={isTable} onChange={onChange} />
    <Text style={{ fontSize: 13 }}>表格</Text>
  </Space>
);

// 日期快捷范围行（与原版对齐的 mock）
const DATE_SHORTCUTS = ['近7天', '近30天', '近60天', '近90天'];
const DateShortcutRow: React.FC<{ active?: string; onSelect?: (v: string) => void }> = ({ active = '近7天', onSelect }) => (
  <Space split={<span style={{ color: '#ddd' }}>|</span>} size={12}>
    {DATE_SHORTCUTS.map(d => (
      <a
        key={d}
        onClick={() => onSelect?.(d)}
        style={{ color: d === active ? '#1677ff' : '#333', fontWeight: d === active ? 600 : 400 }}
      >
        {d}
      </a>
    ))}
  </Space>
);

// ---------- 节点 3：数据查询（图表/数据 Switch 二选一，默认图表；图表类型下拉在图表视图右上角） ----------
const MultiRowResultNode: React.FC<{
  card: string;
  log: (node: string, detail: string) => void;
  columns: ColumnType[];
  rows: any[];
  question: string;
  defaultChartType?: ChartType;
  visibleRows?: number; // 动画用：表格已出现行数，undefined=全部
  costMs?: number;
  forceIsTable?: boolean; // 动画用：外部控制 图表/数据 Switch
}> = ({ card, log, columns, rows, question, defaultChartType = 'bar', visibleRows, costMs = 82, forceIsTable }) => {
  const [chartType, setChartType] = useState<ChartType>(defaultChartType);
  const [isTableState, setIsTable] = useState(false); // false=图表，true=数据
  const isTable = forceIsTable !== undefined ? forceIsTable : isTableState;
  const [dateShortcut, setDateShortcut] = useState('近7天');
  const node = '数据查询';
  const shownRows = visibleRows === undefined ? rows : rows.slice(0, visibleRows);
  const chartData = makeMsgData(columns, shownRows);
  const metricField = columns.find(c => c.showType === 'NUMBER')!;
  const categoryField = columns.find(c => c.showType === 'CATEGORY')!;

  const changeChartType = (t: ChartType) => {
    setChartType(t);
    log(node, `图表类型下拉切换为「${CHART_TYPE_LABEL[t]}」`);
  };

  const switchToTable = (v: boolean) => {
    setIsTable(v);
    log(node, `Switch 切换到「${v ? '数据' : '图表'}」视图`);
  };

  const exportButtons = (
    <Space style={{ marginTop: 8 }}>
      <Button size="small" icon={<DownloadOutlined />} onClick={() => log(node, '点击「导出数据」（mock）')}>
        导出数据
      </Button>
      <Button size="small" icon={<DownloadOutlined />} onClick={() => log(node, '点击「导出图片」（mock）')}>
        导出图片
      </Button>
    </Space>
  );

  return (
    <Card
      size="small"
      title={
        <Space>
          <span style={{ color: '#52c41a', fontSize: 16 }}>✓</span>
          {`数据查询（耗时: ${costMs}ms）`}
        </Space>
      }
      extra={<ChartDataSwitch isTable={isTable} onChange={switchToTable} />}
      style={{ marginBottom: 12 }}
    >
      {isTable ? (
        // 数据视图：只有表格 + 导出按钮
        <div>
          <ChatTable data={chartData} question={question} loading={false} />
          {exportButtons}
        </div>
      ) : (
        // 图表视图：内层灰底卡片，问题标题 + 日期快捷范围 + 右上角图表类型下拉 + 图表
        <div style={{ background: '#f7f8fa', borderRadius: 8, padding: 16 }}>
          <div style={{ fontWeight: 600, fontSize: 15, marginBottom: 12 }}>{question}</div>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
            <DateShortcutRow active={dateShortcut} onSelect={v => { setDateShortcut(v); log(node, `日期快捷范围切到「${v}」（mock，数据不变）`); }} />
            <ChartTypeSelect value={chartType} onChange={changeChartType} />
          </div>
          {chartType === 'line' && <LineChart columns={columns} rows={shownRows} />}
          {chartType === 'bar' && (
            <Bar data={chartData} question="" loading={false} metricField={metricField} />
          )}
          {chartType === 'pie' && (
            <Pie data={chartData} question="" loading={false} metricField={metricField} categoryField={categoryField} />
          )}
        </div>
      )}
    </Card>
  );
};

// ---------- 思考过程节点（可折叠；默认折叠只显示 思考中…/已完成（N 字）；播放时逐字流式） ----------
export const THINKING_TEXT = `用户提问「各公司名称的探测金额是多少」。先做意图识别：这是一个聚合类指标查询，指标为探测金额，维度是公司名称。
接着检查召回结果：命中指标 probe_amount，命中维度 company、date，无需追加实体过滤。
然后考虑 SQL 结构：按 company 分组并对 probe_amount 求和，日期范围用筛选条件中的 2025-01-01 ~ 2025-01-31。
最后检查排序：为了便于阅读按探测金额降序排列。无歧义字段，无需二次澄清。`;

const ThinkingNode: React.FC<{
  card: string;
  log: (node: string, detail: string) => void;
  text?: string;
  visibleLen?: number; // 动画用：当前已流式出的字数，undefined=已完成
  costMs?: number;
}> = ({ card, log, text = THINKING_TEXT, visibleLen, costMs = 830 }) => {
  const [open, setOpen] = useState(false);
  const streaming = visibleLen !== undefined && visibleLen < text.length;
  const shown = streaming ? text.slice(0, visibleLen) : text;
  const node = '思考过程';
  return (
    <Card
      size="small"
      style={{
        marginBottom: 12,
        border: 'none',
        boxShadow: 'none',
        borderLeft: '3px solid #ffd591',
        background: '#fffbe6',
      }}
      title={
        <Space>
          <span style={{ color: '#fa8c16' }}>💭</span>
          <Text>思考过程</Text>
          {streaming ? (
            <Tag color="orange">思考中…（{visibleLen} 字）</Tag>
          ) : (
            <Tag color="green">已完成（{text.length} 字，耗时 {costMs}ms）</Tag>
          )}
        </Space>
      }
      extra={
        <Button
          size="small"
          onClick={() => {
            setOpen(!open);
            log(node, open ? '折叠思考过程' : '展开思考过程');
          }}
        >
          {open ? '收起' : '展开'}
        </Button>
      }
      styles={{ body: open ? {} : { display: 'none' } }}
    >
      <pre
        style={{
          background: 'transparent',
          padding: '4px 12px 4px 8px',
          borderRadius: 6,
          fontSize: 12,
          whiteSpace: 'pre-wrap',
          maxHeight: 300,
          overflow: 'auto',
        }}
      >
        {shown}
        {streaming && <span style={{ animation: 'blink 1s steps(1) infinite' }}>▋</span>}
      </pre>
    </Card>
  );
};

// ---------- 错误态数据查询节点（场景 D：执行失败） ----------
const SIMILAR_QUESTIONS = ['各公司名称的探测金额总额是多少（mock）', '探测金额最高的前 5 家公司（mock）', '最近 30 天探测金额按公司分布（mock）'];

const ErrorExecNode: React.FC<{
  card: string;
  log: (node: string, detail: string) => void;
  errorAppear?: boolean; // 动画用：错误是否已出现
}> = ({ card, log, errorAppear = true }) => {
  const node = '数据查询';
  return (
    <Card
      size="small"
      title={
        <Space>
          <CloseCircleOutlined style={{ color: '#ff4d4f' }} />
          {'数据查询（耗时: 82ms）'}
        </Space>
      }
      style={{ marginBottom: 12 }}
    >
      {errorAppear ? (
        <div>
          <div
            style={{
              background: '#fff2f0',
              border: '1px solid #ffccc7',
              borderRadius: 8,
              padding: 16,
              display: 'flex',
              alignItems: 'flex-start',
              gap: 12,
            }}
          >
            <CloseCircleOutlined style={{ color: '#ff4d4f', fontSize: 22, marginTop: 2 }} />
            <div>
              <div style={{ fontWeight: 600, marginBottom: 4 }}>执行失败（RUN_ERROR）</div>
              <div style={{ color: '#555' }}>
                ORA-32034: 不支持的 WITH 子句用法（mock 错误原因，最终执行 SQL 未通过数据库校验）
              </div>
              <Button
                size="small"
                style={{ marginTop: 8 }}
                icon={<SearchOutlined />}
                onClick={() => log(node, '点击「再试一次」（mock，重新发起执行）')}
              >
                再试一次
              </Button>
            </div>
          </div>
          <Space style={{ marginTop: 8 }}>
            <Button size="small" icon={<DownloadOutlined />} disabled>
              导出数据
            </Button>
            <Button size="small" icon={<DownloadOutlined />} disabled>
              导出图片
            </Button>
          </Space>
        </div>
      ) : (
        <Text type="secondary">正在执行 SQL…</Text>
      )}
      <div style={{ marginTop: 12 }}>
        <Text type="secondary">推荐相似问题：</Text>
        {SIMILAR_QUESTIONS.map(q => (
          <a
            key={q}
            style={{ display: 'block', marginTop: 4 }}
            onClick={() => log(node, `点击推荐相似问题「${q}」（mock）`)}
          >
            {q}
          </a>
        ))}
      </div>
    </Card>
  );
};

// ---------- 场景 D：执行失败（含播放：演到 sql_execute 后进入错误态） ----------
const ERROR_EXEC_STEPS: { phase: string; delay: number; sqlTab?: string; thinkLen?: number; event: string; detail: string }[] = [
  { phase: 'thinking', delay: 400, thinkLen: 80, event: 'TEXT_MESSAGE_CONTENT', detail: '思考过程流式输出前 80 字' },
  { phase: 'thinking', delay: 600, thinkLen: 180, event: 'TEXT_MESSAGE_CONTENT', detail: '思考过程流式输出至 180 字' },
  { phase: 'thinking', delay: 600, thinkLen: THINKING_TEXT.length, event: 'STATE', detail: '思考过程完成' },
  { phase: 'sqlTab', delay: 600, sqlTab: 'llmS2sql', event: 'STATE', detail: 'SQL 生成高亮 Tab「LLM解析S2SQL」' },
  { phase: 'sqlTab', delay: 600, sqlTab: 'correctedS2sql', event: 'TOOL_CALL_ARGS', detail: 'tool=correctSql，增量生成修正 S2SQL' },
  { phase: 'sqlTab', delay: 600, sqlTab: 'finalSql', event: 'TOOL_CALL', detail: 'tool=executeSql，开始执行最终 SQL' },
  { phase: 'error', delay: 800, event: 'RUN_ERROR', detail: 'SQL 执行失败：ORA-32034（mock），数据查询进入错误态' },
];

const ScenarioErrorExecCard: React.FC<{ log: (card: string, node: string, detail: string) => void }> = ({ log }) => {
  const [phase, setPhase] = useState('idle');
  const [thinkLen, setThinkLen] = useState<number | undefined>(undefined);
  const [sqlTab, setSqlTab] = useState<string>('finalSql');
  const timers = useRef<any[]>([]);
  useEffect(() => () => timers.current.forEach(clearTimeout), []);
  const name = '场景 D';

  const play = () => {
    timers.current.forEach(clearTimeout);
    setPhase('idle');
    setThinkLen(0);
    setSqlTab('llmS2sql');
    log(name, '播放', '▶ 开始播放：演到 sql_execute 后进入错误态');
    let acc = 300;
    ERROR_EXEC_STEPS.forEach(step => {
      acc += step.delay;
      timers.current.push(
        setTimeout(() => {
          setPhase(step.phase);
          if (step.thinkLen !== undefined) setThinkLen(step.thinkLen);
          if (step.sqlTab) setSqlTab(step.sqlTab);
          const node = step.phase === 'thinking' ? '思考过程' : step.phase === 'error' ? '数据查询' : 'SQL 生成';
          log(name, node, `[${step.event}] ${step.detail}`);
        }, acc)
      );
    });
  };

  const sqlOpen = phase === 'idle' ? true : true;
  return (
    <Card
      title={
        <Space>
          <Title level={4} style={{ margin: 0 }}>
            场景 D：
          </Title>
          <Text type="secondary" style={{ fontSize: 14 }}>「各公司名称的探测金额是多少（SQL 执行失败）」</Text>
          <Button type="primary" icon={<PlayCircleOutlined />} onClick={play} style={{ marginLeft: 16 }}>
            播放
          </Button>
        </Space>
      }
      style={{ marginBottom: 32 }}
    >
      <ThinkingNode card={name} log={(n, d) => log(name, n, d)} visibleLen={phase === 'idle' || phase === 'error' ? undefined : thinkLen ?? 0} />
      <IntentNode
        card={name}
        log={(n, d) => log(name, n, d)}
        info={{ dataSet: '企业数据集', queryMode: '聚合模式', metrics: ['探测金额'], drillDimensions: ['公司名称'] }}
      />
      <SqlNode card={name} log={(n, d) => log(name, n, d)} forceOpen={sqlOpen} activeTab={sqlTab} costMs={95} />
      <ErrorExecNode card={name} log={(n, d) => log(name, n, d)} errorAppear={phase === 'idle' || phase === 'error'} />
      <Text type="secondary" style={{ fontSize: 12 }}>
        说明：场景 D 数据查询为执行失败态（RUN_ERROR）：红色错误标识 + 真实原因 + 再试一次；导出数据/图片置灰，推荐相似问题仍可用。
      </Text>
    </Card>
  );
};

// ---------- 场景 E：解析失败（LLM 返回无法解析/候选为空，后续节点不出现） ----------
const ScenarioErrorParseCard: React.FC<{ log: (card: string, node: string, detail: string) => void }> = ({ log }) => {
  const name = '场景 E';
  return (
    <Card
      title={
        <Title level={4} style={{ margin: 0 }}>
          场景 E：<Text type="secondary" style={{ fontSize: 14 }}>「把那个弄一下（无法解析/候选为空）」</Text>
        </Title>
      }
      style={{ marginBottom: 32 }}
    >
      <ThinkingNode card={name} log={(n, d) => log(name, n, d)} />
      <Card
        size="small"
        title={
          <Space>
            <CloseCircleOutlined style={{ color: '#ff4d4f' }} />
            {'意图解析（耗时: 6500ms）'}
          </Space>
        }
        style={{ marginBottom: 12 }}
      >
        <Space wrap size={12} style={{ marginBottom: 12 }}>
          <DatabaseOutlined />
          <InfoChip label="数据集" value="企业数据集" />
        </Space>
        <div
          style={{
            background: '#fff2f0',
            border: '1px solid #ffccc7',
            borderRadius: 8,
            padding: 16,
            display: 'flex',
            alignItems: 'flex-start',
            gap: 12,
          }}
        >
          <CloseCircleOutlined style={{ color: '#ff4d4f', fontSize: 22, marginTop: 2 }} />
          <div>
            <div style={{ fontWeight: 600, marginBottom: 4 }}>解析失败（RUN_ERROR）</div>
            <div style={{ color: '#555' }}>
              LLM 返回内容无法解析为候选（候选为空，mock）：输入缺少可识别的指标/维度关键词，无法生成 S2SQL。
            </div>
            <Button
              size="small"
              style={{ marginTop: 8 }}
              icon={<SearchOutlined />}
              onClick={() => log(name, '意图解析', '点击「再试一次」（mock，重新发起解析）')}
            >
              再试一次
            </Button>
          </div>
        </div>
      </Card>
      <div style={{ marginBottom: 12 }}>
        <Text type="secondary">推荐相似问题：</Text>
        {SIMILAR_QUESTIONS.map(q => (
          <a
            key={q}
            style={{ display: 'block', marginTop: 4 }}
            onClick={() => log(name, '意图解析', `点击推荐相似问题「${q}」（mock）`)}
          >
            {q}
          </a>
        ))}
      </div>
      <Text type="secondary" style={{ fontSize: 12 }}>
        说明：场景 E 意图解析失败后，SQL 生成 / 数据查询节点不出现；顶部思考过程完整保留，便于排查。
      </Text>
    </Card>
  );
};

// ---------- 场景配置 ----------
const SCENARIOS: { name: string; question: string; info: IntentInfo; note: string; result: React.ReactNode }[] = [
  {
    name: '场景 A',
    question: '探测金额是多少（单值结果 1000）',
    info: { dataSet: '探测记录', queryMode: '聚合模式', metrics: ['探测金额'], drillDimensions: ['日期'] },
    note: '说明：场景 A 数据查询只渲染指标卡（chat-sdk MetricCard），按 owner 意见不出图表/数据 Tab。',
    result: null as any, // 见下方渲染
  },
  {
    name: '场景 B',
    question: '各公司名称的探测金额是多少（多行 7 家公司）',
    info: { dataSet: '探测记录', queryMode: '聚合模式', metrics: ['探测金额'], drillDimensions: ['公司名称'] },
    note: '说明：场景 B 数据查询为图表/数据 Switch 二选一（默认图表），图表类型下拉在图表视图右上角（mock 驱动）。',
    result: null as any,
  },
  {
    name: '场景 C',
    question: '最近两周探测金额的趋势（时间序列多行）',
    info: { dataSet: 'winbuddy 数据集', queryMode: '聚合模式', metrics: ['会话数'], drillDimensions: ['会话日期'] },
    note: '说明：场景 C 与场景 B 同结构（图表/数据 Switch 二选一），默认折线图（原型内临时 echarts 实现）。',
    result: null as any,
  },
];

const ScenarioCard: React.FC<{
  name: string;
  question: string;
  info: IntentInfo;
  note: string;
  log: (card: string, node: string, detail: string) => void;
  children: React.ReactNode; // 数据查询节点
}> = ({ name, question, info, note, log, children }) => (
  <Card
    title={
      <Title level={4} style={{ margin: 0 }}>
        {name}：<Text type="secondary" style={{ fontSize: 14 }}>「{question}」</Text>
      </Title>
    }
    style={{ marginBottom: 32 }}
  >
    <ThinkingNode card={name} log={(n, d) => log(name, n, d)} />
    <IntentNode card={name} log={(n, d) => log(name, n, d)} info={info} />
    <SqlNode card={name} log={(n, d) => log(name, n, d)} />
    {children}
    <Text type="secondary" style={{ fontSize: 12 }}>{note}</Text>
  </Card>
);

// ---------- 演示卡（▶ 播放逐节点逐行动画；思考过程在最顶部，先于意图解析） ----------
type AnimPhase = 'idle' | 'thinking' | 'intentLine1' | 'intentLine2' | 'recall' | 'sqlAppear' | 'sqlTab' | 'resultAppear' | 'tableSwitch' | 'done';

const DEMO_STEPS: { phase: AnimPhase; delay: number; sqlTab?: string; tableRows?: number; thinkLen?: number; event: string; detail: string }[] = [
  { phase: 'thinking', delay: 400, thinkLen: 80, event: 'TEXT_MESSAGE_CONTENT', detail: '思考过程区块最先出现在卡片顶部，逐字流式输出前 80 字' },
  { phase: 'thinking', delay: 600, thinkLen: 180, event: 'TEXT_MESSAGE_CONTENT', detail: '思考过程流式输出至 180 字' },
  { phase: 'thinking', delay: 600, thinkLen: THINKING_TEXT.length, event: 'STATE', detail: '推理结束，折叠为「已完成（N 字，耗时）」，开始渲染意图解析节点' },
  { phase: 'intentLine1', delay: 500, event: 'STATE', detail: '意图解析节点出现，首行渲染：数据集 / 查询模式 / 指标 / 下钻维度' },
  { phase: 'intentLine1', delay: 600, event: 'STATE', detail: 'chip 逐个点亮：数据集「探测记录」→ 查询模式「聚合模式」→ 指标「探测金额」→ 下钻维度「公司名称」' },
  { phase: 'intentLine2', delay: 700, event: 'STATE', detail: '意图解析第二行渲染：筛选条件（日期范围）+ 重新查询按钮' },
  { phase: 'recall', delay: 700, event: 'TOOL_CALL', detail: 'tool=schemaRecall，召回信息 Tab：命中指标/维度列表' },
  { phase: 'sqlAppear', delay: 800, thinkLen: 280, event: 'TOOL_CALL', detail: 'tool=generateSql，SQL 生成节点出现（耗时: 71ms），新推理追加到顶部思考过程区块（不新开节点）' },
  { phase: 'sqlTab', delay: 500, sqlTab: 'schema', event: 'STATE', detail: 'SQL 生成高亮 Tab「Schema映射」' },
  { phase: 'sqlTab', delay: 600, sqlTab: 'fewshot', event: 'STATE', detail: 'SQL 生成高亮 Tab「Few-shot示例」' },
  { phase: 'sqlTab', delay: 600, sqlTab: 'llmS2sql', thinkLen: 360, event: 'TOOL_CALL_ARGS', detail: 'tool=generateSql，增量生成 LLM S2SQL，推理继续追加至 360 字，高亮 Tab「LLM解析S2SQL」' },
  { phase: 'sqlTab', delay: 600, thinkLen: THINKING_TEXT.length + 90, event: 'STATE', detail: '追加推理完成，思考过程折叒为「已完成」' },
  { phase: 'sqlTab', delay: 400, sqlTab: 'correctedS2sql', event: 'STATE', detail: 'SQL 生成高亮 Tab「修正S2SQL」' },
  { phase: 'sqlTab', delay: 600, sqlTab: 'finalSql', event: 'TOOL_CALL', detail: 'tool=executeSql，SQL 生成高亮 Tab「最终执行SQL」' },
  { phase: 'resultAppear', delay: 800, event: 'STATE', detail: '数据查询节点出现（耗时: 82ms），默认图表视图，图表自下而上绘制' },
  { phase: 'tableSwitch', delay: 700, tableRows: 3, event: 'STATE', detail: '右上角 Switch 切到「数据」视图，表格逐行出现：3/7 行' },
  { phase: 'tableSwitch', delay: 500, tableRows: 5, event: 'STATE', detail: '表格逐行出现：5/7 行' },
  { phase: 'tableSwitch', delay: 500, tableRows: 7, event: 'STATE', detail: '表格逐行出现：7/7 行' },
  { phase: 'done', delay: 500, tableRows: undefined, event: 'STATE', detail: '播放完成，切回图表视图，全部节点渲染完毕' },
];

const DemoCard: React.FC<{ log: (card: string, node: string, detail: string) => void }> = ({ log }) => {
  const [phase, setPhase] = useState<AnimPhase>('idle');
  const [sqlTab, setSqlTab] = useState<string>();
  const [tableRows, setTableRows] = useState<number>();
  const [thinkLen, setThinkLen] = useState<number>();
  const timers = useRef<any[]>([]);
  const clearTimers = () => {
    timers.current.forEach(clearTimeout);
    timers.current = [];
  };
  useEffect(() => clearTimers, []);

  const play = () => {
    clearTimers();
    setPhase('idle');
    setSqlTab(undefined);
    setTableRows(undefined);
    setThinkLen(undefined);
    log('演示卡', '播放', '▶ 开始播放：按真实流式顺序演示（模拟 AG-UI 事件流）');
    let acc = 300;
    DEMO_STEPS.forEach(step => {
      acc += step.delay;
      timers.current.push(
        setTimeout(() => {
          setPhase(step.phase);
          if (step.sqlTab) setSqlTab(step.sqlTab);
          if (step.tableRows !== undefined) setTableRows(step.tableRows);
          if (step.thinkLen !== undefined) setThinkLen(step.thinkLen);
          if (step.phase === 'done') setTableRows(undefined);
          log('演示卡', step.phase === 'sqlTab' || step.phase === 'sqlAppear' ? 'SQL 生成' : step.phase === 'thinking' ? '思考过程' : step.phase.startsWith('intent') || step.phase === 'recall' ? '意图解析' : '数据查询', `[${step.event}] ${step.detail}`);
        }, acc)
      );
    });
  };

  const intentVisible =
    phase === 'idle' ? undefined : phase === 'intentLine1' ? 1 : phase === 'intentLine2' ? 1 : 2;
  const sqlOpen = phase === 'idle' ? undefined : phase === 'sqlAppear' || phase === 'sqlTab';
  const resultVisible = phase === 'idle' ? undefined : ['resultAppear', 'tableSwitch', 'done'].includes(phase);
  const forceIsTable = phase === 'tableSwitch' ? true : phase === 'done' ? false : undefined;

  return (
    <Card
      title={
        <Space>
          <Title level={4} style={{ margin: 0 }}>
            演示卡：
          </Title>
          <Text type="secondary" style={{ fontSize: 14 }}>点击播放，按真实流式顺序逐节点逐行渲染（各公司探测金额）</Text>
          <Button type="primary" icon={<PlayCircleOutlined />} onClick={play} style={{ marginLeft: 16 }}>
            播放
          </Button>
        </Space>
      }
      style={{ marginBottom: 32 }}
    >
      <ThinkingNode
        card="演示卡"
        log={(n, d) => log('演示卡', n, d)}
        visibleLen={
          phase === 'idle' || phase === 'done'
            ? undefined
            : thinkLen ?? 0
        }
      />
      <div style={{ display: phase === 'idle' || phase === 'thinking' ? 'none' : 'block' }}>
        <IntentNode
          card="演示卡"
          log={(n, d) => log('演示卡', n, d)}
          info={{ dataSet: '探测记录', queryMode: '聚合模式', metrics: ['探测金额'], drillDimensions: ['公司名称'] }}
          visibleLines={intentVisible}
        />
      </div>
      {['sqlAppear', 'sqlTab', 'resultAppear', 'tableSwitch', 'done'].includes(phase) && (
        <SqlNode card="演示卡" log={(n, d) => log('演示卡', n, d)} forceOpen={sqlOpen} activeTab={sqlTab} />
      )}
      {resultVisible && (
        <MultiRowResultNode
          card="演示卡"
          log={(n, d) => log('演示卡', n, d)}
          columns={companyColumns}
          rows={companyRows}
          question="各公司名称的探测金额"
          defaultChartType="bar"
          forceIsTable={forceIsTable}
          visibleRows={phase === 'done' || phase === 'resultAppear' ? undefined : tableRows}
        />
      )}
      <Text type="secondary" style={{ fontSize: 12 }}>
        说明：演示卡与场景卡组件相同，播放顺序为 思考过程（流式，含 SQL 阶段追加）→ 意图解析 → SQL 生成 → 数据查询（状态面板打印模拟的 TOOL_CALL/STATE 事件）。
      </Text>
    </Card>
  );
};

// ---------- 页面 ----------
const ChatItemWorkflowPrototype: React.FC = () => {
  const { logs, log } = useStatusPanel();
  const wrapper = useMemo(
    () => (card: string) => (node: string, detail: string) => log(card, node, detail),
    [log]
  );

  return (
    <div style={{ padding: 24, maxWidth: 900, background: '#f5f5f5', minHeight: '100vh' }}>
      <StatusPanel logs={logs} />
      <div style={{ marginBottom: 24 }}>
        <Title level={3} style={{ marginBottom: 4 }}>
          PROTOTYPE v3 · 问答卡片 Workflow 布局原型
        </Title>
        <Text type="secondary">
          一次性原型（分支 prototype/chat-item-workflow，全部 mock 数据）：意图解析首行含数据集/查询模式/指标/下钻维度；
          SQL 生成带耗时、默认折叠、Tab 补全（Schema映射/Few-shot示例/LLM解析S2SQL/修正S2SQL/最终执行SQL）；
          数据查询为图表/数据 Switch 二选一（默认图表），图表类型下拉在图表视图右上角；思考过程区块位于卡片最顶部（播放时先思考后出节点，SQL 阶段推理追加到同一区块）。
        </Text>
      </div>

      <DemoCard log={log} />

      {SCENARIOS.map(s => (
        <ScenarioCard key={s.name} name={s.name} question={s.question} info={s.info} note={s.note} log={log}>
          {s.name === '场景 A' ? (
            <Card
              size="small"
              title={
                <Space>
                  <DatabaseOutlined style={{ color: '#52c41a' }} />
                  {'数据查询（耗时: 82ms）'}
                </Space>
              }
              extra={<Tag color="orange">单值结果：仅指标卡，无图表/数据 Tab</Tag>}
              style={{ marginBottom: 12 }}
            >
              <div style={{ maxWidth: 420 }}>
                <MetricCard data={singleData} question="探测金额" loading={false} />
              </div>
            </Card>
          ) : s.name === '场景 B' ? (
            <MultiRowResultNode card="场景 B" log={wrapper('场景 B')} columns={companyColumns} rows={companyRows} question="各公司名称的探测金额" defaultChartType="bar" />
          ) : (
            <MultiRowResultNode card="场景 C" log={wrapper('场景 C')} columns={trendColumns} rows={trendRows} question="探测金额趋势" defaultChartType="line" />
          )}
        </ScenarioCard>
      ))}

      <ScenarioErrorExecCard log={log} />
      <ScenarioErrorParseCard log={log} />
    </div>
  );
};

export default ChatItemWorkflowPrototype;
