import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import CommandList from './index';
import { ReconciliationStatus } from './ReconciliationStatus';

const mocks = vi.hoisted(() => ({
  recheck: vi.fn(),
  manager: true,
  message: { success: vi.fn(), error: vi.fn() },
}));
vi.mock('@/services/dag', () => ({ recheckCommand: mocks.recheck }));
vi.mock('antd', async (load) => ({
  ...(await load<typeof import('antd')>()),
  App: { useApp: () => ({ message: mocks.message }) },
}));
vi.mock('@ant-design/pro-components', () => ({
  ProTable: ({
    columns,
  }: {
    columns: Array<{
      title: string;
      render?: (v: unknown, record: unknown) => React.ReactNode;
    }>;
  }) => {
    const row = {
      id: 'dag-1',
      status: 'RUNNING',
      canReconcile: mocks.manager,
      reconciliation: {
        reasonCode: 'TIMEOUT',
        evidenceTime: '2026-10-05T11:20:04.221',
        executionLog: 'sensitive-input',
      },
    };
    return (
      <>
        {columns.map((column) => (
          <div key={column.title}>{column.render?.(null, row)}</div>
        ))}
      </>
    );
  },
}));

beforeEach(() => {
  mocks.manager = true;
  vi.resetAllMocks();
});
afterEach(cleanup);

it.each([
  ['WORKER_NOT_REGISTERED', '等待 Worker 重新注册'],
  ['NOT_FOUND', '查无回执，无法确认是否执行'],
  ['UNSUPPORTED', 'Worker 不支持回执查询'],
  ['EVIDENCE_CONFLICT', '回执与任务记录不一致'],
  ['STEP_UNCONFIRMED', '还有步骤未确认'],
  ['sensitive-input', '执行结果尚未确认'],
])('only shows approved text for %s', (reasonCode, label) => {
  render(
    <ReconciliationStatus
      evidence={{ nodeId: 'a', reasonCode, evidenceTime: 'sensitive-time' }}
    />,
  );
  expect(screen.getByText(label)).toBeInTheDocument();
  expect(screen.queryByText(/sensitive/)).toBeNull();
});

it('shows time and a single manual recheck for authorized users', async () => {
  mocks.recheck.mockResolvedValue({ success: true });
  render(<CommandList />);
  expect(screen.getByText('待核查')).toBeInTheDocument();
  expect(screen.getByText('回执查询超时')).toBeInTheDocument();
  expect(
    screen.getByText('最后证据时间 2026-10-05 11:20:04'),
  ).toBeInTheDocument();
  expect(screen.queryByText(/sensitive/)).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '重新核查' }));
  await waitFor(() => expect(mocks.message.success).toHaveBeenCalledTimes(1));
  expect(mocks.recheck).toHaveBeenCalledWith(expect.any(Number), 'dag-1');
});

it('does not disclose details of rejected requests', async () => {
  mocks.recheck.mockRejectedValue(new Error('sensitive-input'));
  render(<CommandList />);
  fireEvent.click(screen.getByRole('button', { name: '重新核查' }));
  await waitFor(() =>
    expect(mocks.message.error).toHaveBeenCalledWith(
      '核查请求未成功，请稍后重试',
    ),
  );
  expect(mocks.message.success).not.toHaveBeenCalled();
});

it('hides the action for a read-only user', () => {
  mocks.manager = false;
  render(<CommandList />);
  expect(screen.getByText('待核查')).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: '重新核查' })).toBeNull();
  expect(mocks.recheck).not.toHaveBeenCalled();
});
