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
  ['UPGRADE_REVIEW', '升级流程占用，请在升级面板核查'],
  ['UPGRADE_GRAPH_BLOCKED', '同一任务中有节点涉及升级，请人工核查'],
  ['UPGRADE_CONFLICT', '命令或回执与升级台账冲突，已暂停推进'],
  ['UPGRADE_STALE', '升级尝试已变更，旧命令已隔离'],
  ['UPGRADE_REVOKED', '升级命令已撤销或收口，禁止重放'],
  ['UPGRADE_ROLLBACK', '升级正在回滚，请在升级面板核查'],
  ['UPGRADE_OPERATOR_STOP', '升级期间已申请人工停止，禁止自动重启'],
  ['UPGRADE_LOCK_BUSY', '升级执行锁正被占用，等待核查'],
  ['UPGRADE_LOCK_LOST', '无法确认升级执行锁，已暂停推进'],
  ['INSTALL_RECOVERY_DISABLED', '安装恢复已关闭，待人工核查'],
  ['INSTALL_DIGEST_MISMATCH', '安装包摘要与目标版本不符'],
  ['INSTALL_INCOMPLETE', '安装目录或程序文件不完整'],
  ['INSTALL_LINK_MISMATCH', '当前软链未指向目标版本'],
  ['POST_INSTALL_FAILED', '安装后置动作失败或产物不符'],
  ['INSTALL_CONFIG_CHANGED', '安装配置与原快照不符'],
  ['INSTALL_OWNERSHIP_CONFLICT', '存在升级占用或安装归属冲突'],
  ['RESTART_RECOVERY_DISABLED', '重启恢复已关闭，待人工核查'],
  ['RESTART_OWNERSHIP_CONFLICT', '存在升级占用或重启归属冲突'],
  ['RESTART_ORIGINAL_ALIVE', '原进程尚未确认退出'],
  ['RESTART_PROCESS_CHANGED', '新进程身份与启动记录不符'],
  ['RESTART_NOT_READY', '新进程尚未就绪'],
  ['RESTART_CONFIG_CHANGED', '重启配置与目标版本不符'],
  ['RESTART_SUPERSEDED', '已有更新的重启任务，旧结果已隔离'],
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
