import React from 'react';
import { render, screen, fireEvent } from '@testing-library/react';

// 图表子组件依赖 ESM 包（rehype-highlight/@ag-ui 等）jest 无法转译，替换为空实现
jest.mock('../../ChatMsg/Bar', () => ({ __esModule: true, default: () => null }));
jest.mock('../../ChatMsg/Pie', () => ({ __esModule: true, default: () => null }));
jest.mock('../../ChatMsg/Table', () => ({ __esModule: true, default: () => null }));
jest.mock('../../ChatMsg/MetricTrend/MetricTrendChart', () => ({
  __esModule: true,
  default: () => null,
}));

import {
  IntentSummaryView,
  QueryFilterRowView,
  RecallInfoView,
  ResultErrorPanel,
  emptyResultPlaceholder,
} from '../supersonicCatalog';

/**
 * 意图解析 chips：只渲染一个「指标:」/「下钻维度:」标签，后跟并排多个值 tag（不再每个值各带一个标签）。
 */
describe('IntentSummaryView single label with multiple tags', () => {
  it('4 个指标只渲染一个「指标：」标签 + 4 个值 tag', () => {
    const { container } = render(
      <IntentSummaryView
        dataSet="进件数据集"
        queryMode="METRIC_GROUPBY"
        metrics={['提款申请数', '提款申请金额', '授信进件客户数', '授信进件申请数']}
        dimensions={['CREATE_TIME', '更新时间']}
      />,
    );
    const text = container.textContent ?? '';
    expect(text).toContain('数据集：');
    expect(text).toContain('进件数据集');
    expect(text).toContain('查询模式：');
    expect(text).toContain('METRIC_GROUPBY');
    // 每个标签只出现一次
    expect(text.match(/指标：/g)?.length).toBe(1);
    expect(text.match(/下钻维度：/g)?.length).toBe(1);
    // 4 个指标值与 2 个维度值都作为 tag 展示
    expect(screen.getByText('提款申请数')).toBeTruthy();
    expect(screen.getByText('提款申请金额')).toBeTruthy();
    expect(screen.getByText('授信进件客户数')).toBeTruthy();
    expect(screen.getByText('授信进件申请数')).toBeTruthy();
    expect(screen.getByText('CREATE_TIME')).toBeTruthy();
    expect(screen.getByText('更新时间')).toBeTruthy();
    // chip 内共 8 个值 tag（1 数据集 + 1 查询模式 + 4 指标 + 2 维度）
    const tags = container.querySelectorAll('.a2ui-intent-summary .ant-tag');
    expect(tags.length).toBe(8);
  });

  it('指标/维度为空时对应整组 chip 不渲染，也不残留空标签', () => {
    const { container } = render(<IntentSummaryView dataSet="进件数据集" />);
    const text = container.textContent ?? '';
    expect(text).not.toContain('指标：');
    expect(text).not.toContain('下钻维度：');
    expect(text).toContain('数据集：');
    expect(container.querySelectorAll('.ant-tag').length).toBe(1);
  });

  it('owner 实例：公司id/公司名称 两个下钻维度只渲染一个「下钻维度：」标签', () => {
    const { container } = render(
      <IntentSummaryView metrics={['提款申请数']} dimensions={['公司id', '公司名称']} />,
    );
    const text = container.textContent ?? '';
    // 不再出现每个值各带一个「下钻维度:」前缀标签
    expect(text.match(/下钻维度：/g)?.length).toBe(1);
    expect(screen.getByText('公司id')).toBeTruthy();
    expect(screen.getByText('公司名称')).toBeTruthy();
    // 同一 chip 分组内（下钻维度所在 InfoChip）公司id 与 公司名称同为 tag
    const chip = screen.getByText('下钻维度：').closest('.a2ui-info-chip');
    expect(chip?.querySelectorAll('.ant-tag').length).toBe(2);
  });

  it('2 个下钻维度只渲染一个「下钻维度：」标签', () => {
    const { container } = render(
      <IntentSummaryView metrics={['访问量']} dimensions={['部门', '日期']} />,
    );
    const text = container.textContent ?? '';
    expect(text.match(/指标：/g)?.length).toBe(1);
    expect(text.match(/下钻维度：/g)?.length).toBe(1);
    expect(text).toContain('部门');
    expect(text).toContain('日期');
  });
});

/**
 * 召回信息区：召回指标/召回维度各只渲染一个标签，后跟多个值 tag；空列表展示「无」。
 */
describe('RecallInfoView single label with multiple tags', () => {
  it('多值只带一个标签，不重复前缀', () => {
    const { container } = render(
      <RecallInfoView
        metrics={['提款申请数', '提款申请金额', '授信进件申请数']}
        dimensions={['公司id', '公司名称']}
      />,
    );
    const text = container.textContent ?? '';
    expect(text.match(/召回指标：/g)?.length).toBe(1);
    expect(text.match(/召回维度：/g)?.length).toBe(1);
    expect(screen.getByText('提款申请数')).toBeTruthy();
    expect(screen.getByText('授信进件申请数')).toBeTruthy();
    expect(screen.getByText('公司id')).toBeTruthy();
    expect(screen.getByText('公司名称')).toBeTruthy();
    const tags = container.querySelectorAll('.a2ui-recall-info .ant-tag');
    expect(tags.length).toBe(5);
  });

  it('空列表渲染「无」且不残留标签', () => {
    const { container } = render(<RecallInfoView />);
    const text = container.textContent ?? '';
    expect(text.match(/召回指标：/g)?.length).toBe(1);
    expect(text.match(/召回维度：/g)?.length).toBe(1);
    expect(text.match(/无/g)?.length).toBe(2);
    expect(container.querySelectorAll('.ant-tag').length).toBe(0);
  });
});

/**
 * 筛选条件行：仅当确实存在筛选条件（日期区间）时渲染；无筛选/空区间整行不渲染；
 * dateInfo 变化时同步选择器值（重新查询后不再复用旧状态）。
 */
describe('QueryFilterRow conditional rendering', () => {
  it('无 dateInfo / 空对象时整行不渲染', () => {
    const empty1 = render(<QueryFilterRowView />);
    expect(empty1.container.querySelector('.a2ui-query-filter-row')).toBeNull();
    empty1.unmount();
    const empty2 = render(<QueryFilterRowView dateInfo={{}} />);
    expect(empty2.container.querySelector('.a2ui-query-filter-row')).toBeNull();
    empty2.unmount();
    const empty3 = render(<QueryFilterRowView dateInfo={{ startDate: '', endDate: '' }} />);
    expect(empty3.container.textContent ?? '').not.toContain('筛选条件：');
  });

  it('有日期区间时渲染筛选行与重新查询按钮，点击回传格式化区间', () => {
    const onRequery = jest.fn();
    const { container } = render(
      <QueryFilterRowView
        dateInfo={{ startDate: '2026-12-01', endDate: '2026-12-02' }}
        onRequery={onRequery}
      />,
    );
    expect(container.textContent).toContain('筛选条件：');
    expect(screen.getByText('重新查询')).toBeTruthy();
    fireEvent.click(screen.getByText('重新查询'));
    expect(onRequery).toHaveBeenCalledWith({ startDate: '2026-12-01', endDate: '2026-12-02' });
  });

  it('dateInfo 变化时选择器值同步更新（不再复用旧区间）', () => {
    const { container, rerender } = render(
      <QueryFilterRowView dateInfo={{ startDate: '2026-12-01', endDate: '2026-12-02' }} />,
    );
    const inputs = () =>
      Array.from(container.querySelectorAll('.a2ui-query-filter-row input')).map(
        input => (input as HTMLInputElement).value,
      );
    expect(inputs().join(',')).toContain('2026-12-01');
    rerender(
      <QueryFilterRowView dateInfo={{ startDate: '2027-01-01', endDate: '2027-01-31' }} />,
    );
    const values = inputs().join(',');
    expect(values).toContain('2027-01-01');
    expect(values).not.toContain('2026-12-01');
  });
});

/**
 * 数据查询执行失败：卡片渲染红色错误面板 + 再试一次，且不再停留「数据查询中…」假加载态。
 */
describe('ResultView failure state rendering', () => {
  it('errorText 存在时渲染错误面板与可读错误信息', () => {
    const onRetry = jest.fn();
    render(
      <ResultErrorPanel errorText="SQL 执行失败：ORA-00907: missing right parenthesis" onRetry={onRetry} />,
    );
    expect(screen.getByText(/ORA-00907/)).toBeTruthy();
    expect(screen.getByText('再试一次')).toBeTruthy();
    fireEvent.click(screen.getByText('再试一次'));
    expect(onRetry).toHaveBeenCalledTimes(1);
  });

  it('errorText 为空时不渲染错误面板', () => {
    const { container } = render(<ResultErrorPanel errorText="" onRetry={() => {}} />);
    expect(container.querySelector('.a2ui-result-view-error')).toBeNull();
  });

  it('rows 为空 + 执行失败：不再渲染「数据查询中…」占位', () => {
    const { container } = render(<>{emptyResultPlaceholder('SQL 执行失败：ORA-00907')}</>);
    expect(container.textContent).toBe('');
    expect(container.textContent).not.toContain('数据查询中');
  });

  it('rows 为空 + 无失败：保留「数据查询中…」占位（查询进行中）', () => {
    const { container } = render(<>{emptyResultPlaceholder('')}</>);
    expect(container.textContent).toContain('数据查询中…');
  });
});
