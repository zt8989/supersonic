/**
 * A2UI 渲染器：把 AG-UI CUSTOM(a2ui) 事件携带的受限组件目录映射到项目现有
 * React/antd 组件渲染，不引入任意 HTML。组件映射集中在本文件：
 * - chart → ChatMsg/Bar（含 queryId 与推荐图表类型，pie 走 Pie）
 * - table → ChatMsg/Table
 * - text / markdown → ChatMsg/MarkDown
 * - metric_card → antd Statistic 卡片
 * - candidate_selector → 候选切换列表（触发「切换候选」新 run）
 */
import React from 'react';
import { Card, List, Statistic, Typography } from 'antd';
import Bar from '../ChatMsg/Bar';
import Pie from '../ChatMsg/Pie';
import Table from '../ChatMsg/Table';
import MarkDown from '../ChatMsg/MarkDown';
import type { A2uiComponent } from '../../service/agUiStateMachine';

type Props = {
  components: A2uiComponent[];
  question?: string;
  /** 候选切换（切换候选 run：入参只带 parseId） */
  onSwitchCandidate?: (parseId: number) => void;
  activeParseId?: number;
};

function toMsgData(component: A2uiComponent): any {
  return {
    queryId: component.queryId,
    queryState: 'SUCCESS',
    queryColumns: (component.columns || []).map(column => ({
      ...column,
      authorized: true,
    })),
    queryResults: component.data || [],
    chatContext: { id: component.queryId },
    entityInfo: {},
  };
}

const A2uiRenderer: React.FC<Props> = ({
  components,
  question,
  onSwitchCandidate,
  activeParseId,
}) => {
  if (!components?.length) {
    return null;
  }
  return (
    <div className="a2ui-renderer">
      {components.map(component => {
        if (component.type === 'chart') {
          const data = toMsgData(component);
          const typedColumns = (component.columns || []).map((column, index) => ({
            ...column,
            showType: index === 0 ? 'CATEGORY' : 'NUMBER',
          })) as any[];
          const metricField = typedColumns.find(column => column.showType === 'NUMBER');
          const categoryField = typedColumns.find(column => column.showType === 'CATEGORY');
          return component.chartType === 'pie' ? (
            <Pie
              key={component.id}
              data={data}
              question={question || ''}
              loading={false}
              metricField={metricField}
              categoryField={categoryField}
            />
          ) : (
            <Bar
              key={component.id}
              data={data}
              question={question}
              loading={false}
              metricField={metricField}
            />
          );
        }
        if (component.type === 'table') {
          return <Table key={component.id} data={toMsgData(component)} question={question} />;
        }
        if (component.type === 'markdown' || component.type === 'text') {
          return (
            <MarkDown key={component.id} markdown={component.content || component.value || ''} />
          );
        }
        if (component.type === 'metric_card') {
          return (
            <Card key={component.id} size="small" className="a2ui-metric-card">
              <Statistic title={component.title} value={component.value as any} />
            </Card>
          );
        }
        if (component.type === 'candidate_selector') {
          return (
            <Card key={component.id} size="small" title="候选查询">
              <List
                size="small"
                dataSource={component.candidates || []}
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
        return null;
      })}
    </div>
  );
};

export default A2uiRenderer;
