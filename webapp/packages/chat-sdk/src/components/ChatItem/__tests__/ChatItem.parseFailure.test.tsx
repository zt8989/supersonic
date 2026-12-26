import React from 'react';
import { render, screen, waitFor } from '@testing-library/react';
import ChatItem from '../index';
import { PARSE_TIMEOUT_TIP } from '../../../common/constants';
import { chatQueryViaAgUiStream } from '../../../service/agUiChat';

// 只验证解析失败反馈链路（流式 only，无 REST 回退）：把解析阶段不渲染、且依赖 ESM 包
// （rehype-highlight 等）jest 无法转译的子组件替换为空实现
jest.mock('@ag-ui/client', () => ({ __esModule: true, HttpAgent: class {} }));
jest.mock('../ExpandParseTip', () => ({ __esModule: true, default: () => null }));
jest.mock('../../ChatMsg/MarkDown', () => ({ __esModule: true, default: () => null }));
jest.mock('../../Tools', () => ({ __esModule: true, default: () => null }));
jest.mock('../ExecuteItem', () => ({ __esModule: true, default: () => null }));
jest.mock('../SqlItem', () => ({ __esModule: true, default: () => null }));
jest.mock('../SimilarQuestionItem', () => ({ __esModule: true, default: () => null }));

jest.mock('../../../service', () => ({
  deleteQuery: jest.fn(),
  switchEntity: jest.fn(),
}));

jest.mock('../../../service/agUiChat', () => ({
  chatQueryViaAgUiStream: jest.fn(),
}));

const LLM_TIMEOUT_MSG =
  '大模型调用超时（模型 slow-model-for-test，单次超时 60s，HTTP 重试 3 次，第 1 轮）：InterruptedIOException: timeout。请稍后重试，或在「模型管理」调大该模型的「超时时间(秒)」后重试';

/**
 * 解析失败反馈链路（聊天界面只走 AG-UI 流，无同步 REST 兜底）：
 * 流式请求层失败/RUN_ERROR 后必须结束转圈并展示失败原因（issue #53/#69）。
 */
describe('ChatItem parse failure feedback (stream only)', () => {
  beforeEach(() => {
    (chatQueryViaAgUiStream as jest.Mock).mockReset();
  });

  test('流式请求 reject（请求超时）时结束转圈并展示超时提示', async () => {
    (chatQueryViaAgUiStream as jest.Mock).mockRejectedValue({
      code: 'ECONNABORTED',
      message: 'timeout of 120000ms exceeded',
    });
    const { container } = render(<ChatItem msg="超音数访问次数" conversationId={1} agentId={1} />);

    // 请求挂起期间展示「意图解析中」+ loading
    expect(screen.getByText('意图解析中')).toBeInTheDocument();
    expect(container.querySelector('.ss-chat-item-loading')).not.toBeNull();

    await waitFor(() => expect(screen.getByText('意图解析失败')).toBeInTheDocument());
    expect(screen.getByText(PARSE_TIMEOUT_TIP)).toBeInTheDocument();
    // 转圈必须结束：不再渲染「意图解析中」与 loading
    expect(screen.queryByText('意图解析中')).not.toBeInTheDocument();
    expect(container.querySelector('.ss-chat-item-loading')).toBeNull();
    // 不回退同步 REST：只发起流式 run
    expect(chatQueryViaAgUiStream).toHaveBeenCalledTimes(1);
  });

  test('RUN_ERROR（无已渲染节点）时结束转圈并展示失败原因', async () => {
    const runErrorMsg = '服务端解析候选为空，无法生成 S2SQL';
    (chatQueryViaAgUiStream as jest.Mock).mockRejectedValue(
      Object.assign(new Error(runErrorMsg), { isAgUiRunError: true })
    );
    render(<ChatItem msg="超音数访问次数" conversationId={1} agentId={1} />);

    await waitFor(() => expect(screen.getByText('意图解析失败')).toBeInTheDocument());
    expect(screen.getByText(`解析请求失败，请稍后重试或联系管理员：${runErrorMsg}`)).toBeInTheDocument();
    expect(screen.queryByText('意图解析中')).not.toBeInTheDocument();
    expect(chatQueryViaAgUiStream).toHaveBeenCalledTimes(1);
  });

  test('历史消息 parseState=FAILED 时直接展示失败原因，不进入执行态、不重新解析', async () => {
    render(
      <ChatItem
        msg="超音数访问次数"
        questionId={5}
        conversationId={1}
        agentId={1}
        parseInfos={[]}
        msgData={
          {
            queryId: 5,
            parseState: 'FAILED',
            parseErrorMsg: LLM_TIMEOUT_MSG,
          } as any
        }
      />
    );

    await waitFor(() => expect(screen.getByText(LLM_TIMEOUT_MSG)).toBeInTheDocument());
    expect(screen.queryByText('查询出错啦，数据库可能出现异常或者负载繁忙')).not.toBeInTheDocument();
    expect(chatQueryViaAgUiStream).not.toHaveBeenCalled();
  });
});
