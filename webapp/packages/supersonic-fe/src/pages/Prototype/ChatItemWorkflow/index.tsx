/**
 * ⚠️ PROTOTYPE —— 一次性原型，仅用于 owner 评审问答卡片布局，禁止合入主干业务逻辑。
 *
 * 原型目标：沿用原版 ChatBI 的 workflow 节点顺序（意图解析 → SQL 生成 → 数据查询），
 * 每个节点底部用「Tab + 卡片」呈现；单值结果只出指标卡不出图表。
 * 全部 mock 数据，不连后端、无持久化。
 *
 * 复用的现有组件（来自 chat-sdk 源码，umi alias 直指源码）：
 * - ChatMsg/Bar        柱状图
 * - ChatMsg/Table      数据表格
 * - ChatMsg/MetricCard 指标卡
 * 场景 C 的折线图为原型内临时 echarts 实现（原版 MetricTrend 耦合较多，原型从简）。
 */
import React, { useMemo, useState } from 'react';
import {
  Button,
  Card,
  DatePicker,
  Input,
  Space,
  Tabs,
  Tag,
  Typography,
  message,
} from 'antd';
import {
  CopyOutlined,
  DatabaseOutlined,
  DownloadOutlined,
  FileSearchOutlined,
  SearchOutlined,
  ThunderboltOutlined,
} from '@ant-design/icons';
// ⚠️ PROTOTYPE：直接相对引用 chat-sdk 源码（umi alias 亦把 supersonic-chat-sdk 指到该目录）
import Bar from '../../../../../chat-sdk/src/components/ChatMsg/Bar';
import ChatTable from '../../../../../chat-sdk/src/components/ChatMsg/Table';
import MetricCard from '../../../../../chat-sdk/src/components/ChatMsg/MetricCard';
import * as echarts from 'echarts';
import moment from 'moment';
import { ColumnType } from '../../../../../chat-sdk/src/common/type';

const { RangePicker } = DatePicker;
const { TextArea } = Input;
const { Text, Title } = Typography;

// ---------- 状态面板（原型专用：实时打印 Tab / 折叠状态） ----------
type StateLog = { time: string; card: string; node: string; detail: string };

const useStatusPanel = () => {
  const [logs, setLogs] = useState<StateLog[]>([]);
  const log = (card: string, node: string, detail: string) => {
    setLogs(prev =>
      [
        { time: moment().format('HH:mm:ss'), card, node, detail },
        ...prev,
      ].slice(0, 40)
    );
  };
  return { logs, log };
};

const StatusPanel: React.FC<{ logs: StateLog[] }> = ({ logs }) => (
  <Card
    size="small"
    title="状态面板（PROTOTYPE）"
    style={{
      position: 'fixed',
      top: 16,
      right: 16,
      width: 420,
      maxHeight: 420,
      overflow: 'auto',
      zIndex: 1000,
      boxShadow: '0 2px 8px rgba(0,0,0,0.15)',
    }}
  >
    {logs.length === 0 && <Text type="secondary">切换 Tab / 展开折叠节点后，这里会实时打印状态。</Text>}
    {logs.map((item, index) => (
      <div key={index} style={{ fontSize: 12, lineHeight: '20px' }}>
        <Text type="secondary">[{item.time}]</Text> <Tag>{item.card}</Tag>
        <Tag color="blue">{item.node}</Tag> {item.detail}
      </div>
    ))}
  </Card>
);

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
const multiData = makeMsgData(companyColumns, companyRows);

// 场景 C：时间序列
const trendColumns = makeColumns(
  { name: '日期', bizName: 'date', showType: 'DATE', type: 'DATE' },
  { name: '探测金额', bizName: 'probe_amount', showType: 'NUMBER' }
);
const trendRows = Array.from({ length: 14 }).map((_, i) => ({
  date: moment('2025-01-01').add(i, 'days').format('YYYY-MM-DD'),
  probe_amount: 800 + Math.round(Math.sin(i / 2) * 300) + i * 30,
}));
const trendData = makeMsgData(trendColumns, trendRows);

// SQL 文案 mock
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

const RECALL_METRICS = ['探测金额 (probe_amount)'];
const RECALL_DIMENSIONS = ['公司名称 (company)', '日期 (date)'];

// ---------- 通用小组件 ----------
const CodeBlock: React.FC<{ text: string; card: string; node: string; tab: string; onCopy?: () => void }> = ({
  text,
  card,
  node,
  tab,
  onCopy,
}) => {
  const handleCopy = () => {
    navigator.clipboard?.writeText(text).catch(() => {});
    message.success(`已复制${tab}内容`);
    onCopy?.();
  };
  return (
    <div>
      <div style={{ textAlign: 'right', marginBottom: 8 }}>
        <Button size="small" icon={<CopyOutlined />} onClick={handleCopy}>
          复制
        </Button>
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
};

// ---------- 节点 1：意图解析 ----------
const IntentNode: React.FC<{ card: string; log: (node: string, detail: string) => void; dataSet: string; dateRange: [string, string] }> = ({
  card,
  log,
  dataSet,
  dateRange,
}) => {
  const [range, setRange] = useState<any>([moment(dateRange[0]), moment(dateRange[1])]);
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
      <Space wrap style={{ marginBottom: 12 }}>
        <DatabaseOutlined />
        <Text>数据集：</Text>
        <Tag color="geekblue">{dataSet}</Tag>
        <Text>筛选条件：</Text>
        <RangePicker value={range} onChange={v => setRange(v)} />
        <Button
          size="small"
          icon={<SearchOutlined />}
          onClick={() => log('意图解析', `点击「重新查询」，日期范围 ${range?.[0]?.format('YYYY-MM-DD')} ~ ${range?.[1]?.format('YYYY-MM-DD')}`)}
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
        onChange={key => log('意图解析', `切换到 Tab「${key === 'recall' ? '召回信息' : key}」`)}
      />
    </Card>
  );
};

// ---------- 节点 2：SQL 生成（默认折叠） ----------
const SqlNode: React.FC<{ card: string; log: (node: string, detail: string) => void }> = ({ card, log }) => {
  const [open, setOpen] = useState(false);
  const [corrected, setCorrected] = useState(CORRECTED_S2SQL);
  const node = 'SQL 生成';

  const toggle = (next: boolean) => {
    setOpen(next);
    log(node, next ? '展开 SQL 生成节点' : '折叠 SQL 生成节点');
  };

  return (
    <Card
      size="small"
      title={
        <Space>
          <ThunderboltOutlined style={{ color: '#faad14' }} />
          SQL 生成
        </Space>
      }
      extra={
        <Space size="small">
          <Button
            size="small"
            type="link"
            onClick={() => log(node, '点击「LLM 解析 S2SQL」按钮（mock，无实际动作）')}
          >
            LLM 解析 S2SQL
          </Button>
          <Button
            size="small"
            type="link"
            icon={<DownloadOutlined />}
            onClick={() => log(node, '点击「导出日志」按钮（mock，无实际动作）')}
          >
            导出日志
          </Button>
          <Button size="small" onClick={() => toggle(!open)}>
            {open ? '收起' : '展开'}
          </Button>
        </Space>
      }
      style={{ marginBottom: 12 }}
      styles={{ body: open ? {} : { display: 'none' } }}
    >
      <Tabs
        size="small"
        items={[
          {
            key: 'llmS2sql',
            label: 'LLM解析S2SQL',
            children: (
              <CodeBlock
                text={LLM_S2SQL}
                card={card}
                node={node}
                tab="LLM解析S2SQL"
                onCopy={() => log(node, '复制 LLM解析S2SQL')}
              />
            ),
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
                  <Button
                    size="small"
                    icon={<CopyOutlined />}
                    onClick={() => {
                      navigator.clipboard?.writeText(corrected).catch(() => {});
                      message.success('已复制修正S2SQL');
                      log(node, '复制 修正S2SQL');
                    }}
                  >
                    复制
                  </Button>
                </Space>
              </div>
            ),
          },
          {
            key: 'finalSql',
            label: '最终执行SQL',
            children: (
              <CodeBlock
                text={FINAL_SQL}
                card={card}
                node={node}
                tab="最终执行SQL"
                onCopy={() => log(node, '复制 最终执行SQL')}
              />
            ),
          },
        ]}
        onChange={key =>
          log(node, `切换到 Tab「${{ llmS2sql: 'LLM解析S2SQL', correctedS2sql: '修正S2SQL', finalSql: '最终执行SQL' }[key] || key}」`)
        }
      />
    </Card>
  );
};

// ---------- 节点 3：数据查询 ----------
// 场景 B：图表 / 数据 Tab（柱状图）
const MultiRowNode: React.FC<{ card: string; log: (node: string, detail: string) => void }> = ({ card, log }) => (
  <Card
    size="small"
    title={
      <Space>
        <DatabaseOutlined style={{ color: '#52c41a' }} />
        数据查询
      </Space>
    }
    style={{ marginBottom: 12 }}
  >
    <Tabs
      size="small"
      defaultActiveKey="chart"
      items={[
        {
          key: 'chart',
          label: '图表',
          children: (
            <div>
              <Bar data={multiData} question="各公司名称的探测金额" loading={false} metricField={companyColumns[1]} />
              <Space style={{ marginTop: 8 }}>
                <Button size="small" icon={<DownloadOutlined />} onClick={() => log('数据查询', '点击「导出数据」（mock）')}>
                  导出数据
                </Button>
                <Button size="small" icon={<DownloadOutlined />} onClick={() => log('数据查询', '点击「导出图片」（mock）')}>
                  导出图片
                </Button>
              </Space>
            </div>
          ),
        },
        {
          key: 'data',
          label: '数据',
          children: (
            <div>
              <ChatTable data={multiData} question="各公司名称的探测金额" loading={false} />
              <Space style={{ marginTop: 8 }}>
                <Button size="small" icon={<DownloadOutlined />} onClick={() => log('数据查询', '点击「导出数据」（mock）')}>
                  导出数据
                </Button>
                <Button size="small" icon={<DownloadOutlined />} onClick={() => log('数据查询', '点击「导出图片」（mock）')}>
                  导出图片
                </Button>
              </Space>
            </div>
          ),
        },
      ]}
      onChange={key => log(card + ' 数据查询', `切换到 Tab「${key === 'chart' ? '图表' : '数据'}」`)}
    />
  </Card>
);

// 场景 C：折线图 / 数据 Tab
const TrendNode: React.FC<{ card: string; log: (node: string, detail: string) => void }> = ({ card, log }) => {
  const chartRef = React.useRef<HTMLDivElement>(null);
  const [activeTab, setActiveTab] = useState('chart');

  React.useEffect(() => {
    if (activeTab !== 'chart' || !chartRef.current) return;
    const chart = echarts.init(chartRef.current);
    chart.setOption({
      tooltip: { trigger: 'axis' },
      xAxis: { type: 'category', data: trendRows.map(r => r.date) },
      yAxis: { type: 'value' },
      series: [{ type: 'line', name: '探测金额', data: trendRows.map(r => r.probe_amount), smooth: true }],
      grid: { left: 60, right: 20, top: 30, bottom: 40 },
    });
    return () => chart.dispose();
  }, [activeTab]);

  return (
    <Card
      size="small"
      title={
        <Space>
          <DatabaseOutlined style={{ color: '#52c41a' }} />
          数据查询
        </Space>
      }
      style={{ marginBottom: 12 }}
    >
      <Tabs
        size="small"
        defaultActiveKey="chart"
        items={[
          {
            key: 'chart',
            label: '图表',
            children: (
              <div>
                <div ref={chartRef} style={{ width: '100%', height: 360 }} />
                <Space style={{ marginTop: 8 }}>
                  <Button size="small" icon={<DownloadOutlined />} onClick={() => log('数据查询', '点击「导出数据」（mock）')}>
                    导出数据
                  </Button>
                  <Button size="small" icon={<DownloadOutlined />} onClick={() => log('数据查询', '点击「导出图片」（mock）')}>
                    导出图片
                  </Button>
                </Space>
              </div>
            ),
          },
          {
            key: 'data',
            label: '数据',
            children: (
              <div>
                <ChatTable data={trendData} question="探测金额趋势" loading={false} />
                <Space style={{ marginTop: 8 }}>
                  <Button size="small" icon={<DownloadOutlined />} onClick={() => log('数据查询', '点击「导出数据」（mock）')}>
                    导出数据
                  </Button>
                  <Button size="small" icon={<DownloadOutlined />} onClick={() => log('数据查询', '点击「导出图片」（mock）')}>
                    导出图片
                  </Button>
                </Space>
              </div>
            ),
          },
        ]}
        onChange={key => {
          setActiveTab(key);
          log(card + ' 数据查询', `切换到 Tab「${key === 'chart' ? '图表(折线)' : '数据'}」`);
        }}
      />
    </Card>
  );
};

// ---------- 单个场景卡片 ----------
const ScenarioCard: React.FC<{
  name: string;
  question: string;
  log: (card: string, node: string, detail: string) => void;
  result: React.ReactNode;
  sqlCollapsedNote: string;
}> = ({ name, question, log, result, sqlCollapsedNote }) => (
  <Card
    title={<Title level={4} style={{ margin: 0 }}>{name}：<Text type="secondary" style={{ fontSize: 14 }}>「{question}」</Text></Title>}
    style={{ marginBottom: 32 }}
  >
    <IntentNode card={name} log={(n, d) => log(name, n, d)} dataSet="探测记录" dateRange={['2025-01-01', '2025-01-31']} />
    <SqlNode card={name} log={(n, d) => log(name, n, d)} />
    {result}
    <Text type="secondary" style={{ fontSize: 12 }}>{sqlCollapsedNote}</Text>
  </Card>
);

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
          PROTOTYPE · 问答卡片 Workflow 布局原型
        </Title>
        <Text type="secondary">
          一次性原型（分支 prototype/chat-item-workflow，全部 mock 数据）：沿用原版节点顺序
          意图解析 → SQL 生成（默认折叠）→ 数据查询；单值结果只出指标卡。
        </Text>
      </div>

      <ScenarioCard
        name="场景 A"
        question="探测金额是多少（单值结果 1000）"
        log={wrapper('场景 A')}
        result={
          <Card
            size="small"
            title={
              <Space>
                <DatabaseOutlined style={{ color: '#52c41a' }} />
                数据查询
              </Space>
            }
            extra={<Tag color="orange">单值结果：仅指标卡，无图表/数据 Tab</Tag>}
            style={{ marginBottom: 12 }}
          >
            <div style={{ maxWidth: 420 }}>
              <MetricCard data={singleData} question="探测金额" loading={false} />
            </div>
          </Card>
        }
        sqlCollapsedNote="说明：场景 A 数据查询只渲染指标卡（chat-sdk MetricCard），按 owner 意见不出图表/数据 Tab。"
      />

      <ScenarioCard
        name="场景 B"
        question="各公司名称的探测金额是多少（多行 7 家公司）"
        log={wrapper('场景 B')}
        result={<MultiRowNode card="场景 B" log={wrapper('场景 B')} />}
        sqlCollapsedNote="说明：场景 B 数据查询为「图表/数据」双 Tab（柱状图 + 表格），默认图表；图表/数据 Tab 均带导出按钮（mock）。"
      />

      <ScenarioCard
        name="场景 C"
        question="最近两周探测金额的趋势（时间序列多行）"
        log={wrapper('场景 C')}
        result={<TrendNode card="场景 C" log={wrapper('场景 C')} />}
        sqlCollapsedNote="说明：场景 C 数据查询与场景 B 同结构，图表 Tab 为折线图（原型内临时 echarts 实现）。"
      />
    </div>
  );
};

export default ChatItemWorkflowPrototype;
