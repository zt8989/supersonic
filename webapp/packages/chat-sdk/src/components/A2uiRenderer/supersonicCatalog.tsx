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
import React, { useContext, useState } from 'react';
import { z } from 'zod';
import { Catalog, CommonSchemas } from '@a2ui/web_core/v1_0';
import { basicCatalog } from '@a2ui/web_core/catalogs/basic/v1';
import { createComponentImplementation } from '@a2ui/react';
import { Button, Card, Input, List, message, Statistic, Tag, Typography } from 'antd';
import { CopyToClipboard } from 'react-copy-to-clipboard';
import { CopyOutlined } from '@ant-design/icons';
import Bar from '../ChatMsg/Bar';
import Pie from '../ChatMsg/Pie';
import Table from '../ChatMsg/Table';

/** 候选切换回调（应用通过 React Context 注入，触发「切换候选」新 run） */
export const CandidateSelectorContext = React.createContext<{
  onSwitchCandidate?: (parseId: number) => void;
  activeParseId?: number;
}>({});

/** 修正 S2SQL 重新执行回调（应用注入：走 REST execute，保持原行为） */
export const SqlReexecuteContext = React.createContext<{
  onReexecute?: (editedSql: string, queryId?: number) => void;
  /** 重新执行中（按钮 loading） */
  executing?: boolean;
}>({});

export const A2UI_CATALOG_ID = 'supersonic:chat';

/** SQL 代码块（含复制按钮）；editable 时为可编辑 TextArea + 重新执行按钮 */
const SqlCode: React.FC<{ label?: string; sql?: string; editable?: boolean }> = ({
  label,
  sql,
  editable,
}) => {
  const { onReexecute, executing } = useContext(SqlReexecuteContext);
  const [edited, setEdited] = useState<string>();
  const value = edited ?? (sql || '');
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
      {editable ? (
        <Input.TextArea
          className="a2ui-sql-view-editable"
          value={value}
          onChange={e => setEdited(e.target.value)}
          autoSize={{ minRows: 3, maxRows: 12 }}
        />
      ) : (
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
      )}
      {editable && (
        <Button
          size="small"
          type="primary"
          style={{ marginTop: 8 }}
          loading={executing}
          disabled={!value?.trim()}
          onClick={() => onReexecute?.(value)}
        >
          重新执行
        </Button>
      )}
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
  ({ props }) => {
    const metrics = (props.metrics as string[] | undefined) || [];
    const dimensions = (props.dimensions as string[] | undefined) || [];
    return (
      <div className="a2ui-recall-info" style={{ lineHeight: 2 }}>
        <div>
          <Typography.Text type="secondary">召回指标：</Typography.Text>
          {metrics.length > 0 ? (
            metrics.map((name: string) => (
              <Tag key={`m-${name}`} color="blue">{name}</Tag>
            ))
          ) : (
            <Typography.Text type="secondary">无</Typography.Text>
          )}
        </div>
        <div>
          <Typography.Text type="secondary">召回维度：</Typography.Text>
          {dimensions.length > 0 ? (
            dimensions.map((name: string) => (
              <Tag key={`d-${name}`}>{name}</Tag>
            ))
          ) : (
            <Typography.Text type="secondary">无</Typography.Text>
          )}
        </div>
      </div>
    );
  }
);

/** SqlView：SQL 信息 Tab（LLM 解析 S2SQL / 修正 S2SQL / 最终执行 SQL） */
export const SqlViewComponent = createComponentImplementation(
  {
    name: 'SqlView',
    schema: z.object({
      queryId: z.number().optional(),
      label: CommonSchemas.DynamicString.optional(),
      sql: CommonSchemas.DynamicString.optional(),
      editable: CommonSchemas.DynamicBoolean.optional(),
    }),
  },
  ({ props }) => (
    <SqlCode label={props.label} sql={props.sql} editable={props.editable === true} />
  )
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
  ],
  Array.from(basicCatalog.functions.values())
);
