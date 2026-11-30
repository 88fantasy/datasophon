import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import ClusterContext from '@/context/ClusterContext';
import {
  confirmDsUpgradeAcceptance,
  getCurrentDsUpgrade,
} from '@/services/dsUpgrade';
import DsUpgradeAcceptance from './index';

const identity = vi.hoisted(() => ({ user: { id: 1, access: 'admin' } }));
vi.mock('@umijs/max', () => ({
  useModel: () => ({ initialState: { currentUser: identity.user } }),
}));
vi.mock('@/services/dsUpgrade', () => ({
  getCurrentDsUpgrade: vi.fn(),
  confirmDsUpgradeAcceptance: vi.fn(),
}));

const waiting: DATASOPHON.DsUpgradeStatus = {
  upgradeId: 'upgrade-17',
  clusterId: 5,
  serviceInstanceId: 17,
  operationKind: 'UPGRADE',
  phase: 'AWAITING_ACCEPTANCE',
  sourceProgramVersion: '3.4.1',
  targetProgramVersion: '3.4.3',
  observedSchemaVersion: '3.4.3',
};
const accepted: DATASOPHON.DsUpgradeStatus = {
  ...waiting,
  phase: 'SUCCEEDED',
  acceptedBy: 'operator',
  acceptedTime: '2026-11-29 12:00:00',
};
const response = <T extends DATASOPHON.DsUpgradeStatus | null>(data: T) => ({
  success: true,
  data,
});
const refresh = vi.fn(async () => {});
const context = (managers = [7]) => ({
  clusterId: 5,
  clusterInfo: {
    id: 5,
    clusterName: '测试集群',
    clusterCode: 'test',
    clusterFrame: 'physical',
    archType: 'physical' as const,
    clusterManagerList: managers.map((id) => ({ id, username: `user-${id}` })),
  },
});
function view(instanceId = 17, managers?: number[]) {
  return (
    <ClusterContext.Provider value={context(managers)}>
      <DsUpgradeAcceptance
        clusterId={5}
        instanceId={instanceId}
        onAccepted={refresh}
      />
    </ClusterContext.Provider>
  );
}
async function openDialog() {
  fireEvent.click(await screen.findByRole('button', { name: '确认验收' }));
  return screen.findByRole('dialog');
}
async function confirm() {
  const dialog = await openDialog();
  fireEvent.click(within(dialog).getByRole('checkbox'));
  fireEvent.click(within(dialog).getByRole('button', { name: '确认通过验收' }));
}
function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

beforeEach(() => {
  vi.resetAllMocks();
  identity.user = { id: 1, access: 'admin' };
  refresh.mockResolvedValue(undefined);
  vi.mocked(getCurrentDsUpgrade).mockResolvedValue(response(waiting));
  vi.mocked(confirmDsUpgradeAcceptance).mockResolvedValue(response(accepted));
});

describe('DS upgrade acceptance', () => {
  it('shows version/schema, refreshes before confirmation and requires acknowledgement; cancel never posts', async () => {
    render(view());
    expect(await screen.findByText('升级待验收')).toBeInTheDocument();
    expect(screen.getByText('3.4.1 → 3.4.3')).toBeInTheDocument();
    expect(screen.getByText('数据库：3.4.3')).toBeInTheDocument();
    const dialog = await openDialog();
    expect(getCurrentDsUpgrade).toHaveBeenCalledTimes(2);
    expect(
      within(dialog).getByText('升级编号：upgrade-17'),
    ).toBeInTheDocument();
    expect(
      within(dialog).getByRole('button', { name: '确认通过验收' }),
    ).toBeDisabled();
    fireEvent.click(within(dialog).getByRole('button', { name: /取\s*消/ }));
    expect(confirmDsUpgradeAcceptance).not.toHaveBeenCalled();
  });

  it('allows this cluster manager, posts once and refreshes accepted state and parent details', async () => {
    identity.user = { id: 7, access: 'user' };
    const pending = deferred<ReturnType<typeof response>>();
    vi.mocked(confirmDsUpgradeAcceptance).mockReturnValue(
      pending.promise as never,
    );
    render(view());
    const dialog = await openDialog();
    fireEvent.click(within(dialog).getByRole('checkbox'));
    const button = within(dialog).getByRole('button', { name: '确认通过验收' });
    fireEvent.click(button);
    fireEvent.click(button);
    expect(confirmDsUpgradeAcceptance).toHaveBeenCalledTimes(1);
    expect(confirmDsUpgradeAcceptance).toHaveBeenCalledWith(5, 'upgrade-17');
    expect(refresh).not.toHaveBeenCalled();
    vi.mocked(getCurrentDsUpgrade).mockResolvedValue(response(accepted));
    await act(async () => {
      pending.resolve(response(accepted));
    });
    await waitFor(() =>
      expect(screen.queryByLabelText('DS 升级验收')).not.toBeInTheDocument(),
    );
    expect(screen.queryByText('升级验收通过')).not.toBeInTheDocument();
    await waitFor(() => expect(refresh).toHaveBeenCalledTimes(1));
    expect(
      screen.queryByRole('button', { name: '确认验收' }),
    ).not.toBeInTheDocument();
  });

  it.each([
    9, 8,
  ])('does not query or offer acceptance to a non-manager user %s', async (id) => {
    identity.user = { id, access: 'user' };
    const { container } = render(view());
    expect(container).toBeEmptyDOMElement();
    expect(getCurrentDsUpgrade).not.toHaveBeenCalled();
    expect(confirmDsUpgradeAcceptance).not.toHaveBeenCalled();
  });

  it('does not grant permission using another cluster context', () => {
    identity.user = { id: 7, access: 'user' };
    const ctx = context();
    ctx.clusterInfo.id = 6;
    render(
      <ClusterContext.Provider value={ctx}>
        <DsUpgradeAcceptance
          clusterId={5}
          instanceId={17}
          onAccepted={refresh}
        />
      </ClusterContext.Provider>,
    );
    expect(getCurrentDsUpgrade).not.toHaveBeenCalled();
  });

  it.each([
    'PREPARED',
    'FAILED',
    'INDETERMINATE',
    'STOPPED_OPERATOR',
    'ROLLED_BACK',
  ])('does not offer acceptance during %s', async (phase) => {
    vi.mocked(getCurrentDsUpgrade).mockResolvedValue(
      response({ ...waiting, phase }),
    );
    render(view());
    await screen.findByRole('button', { name: '刷新状态' });
    expect(
      screen.queryByRole('button', { name: '确认验收' }),
    ).not.toBeInTheDocument();
  });

  it('hides all upgrade details and controls when loading an accepted upgrade', async () => {
    vi.mocked(getCurrentDsUpgrade).mockResolvedValue(response(accepted));
    render(view());
    await waitFor(() =>
      expect(screen.queryByLabelText('DS 升级验收')).not.toBeInTheDocument(),
    );
    expect(screen.queryByText('3.4.1 → 3.4.3')).not.toBeInTheDocument();
    expect(screen.queryByText('数据库：3.4.3')).not.toBeInTheDocument();
    expect(screen.queryByText(/验收人/)).not.toBeInTheDocument();
    expect(screen.queryByRole('button')).not.toBeInTheDocument();
    expect(confirmDsUpgradeAcceptance).not.toHaveBeenCalled();
  });

  it('keeps completed installation details visible', async () => {
    vi.mocked(getCurrentDsUpgrade).mockResolvedValue(
      response({ ...accepted, operationKind: 'INSTALL' }),
    );
    render(view());
    expect(await screen.findByText('安装完成')).toBeInTheDocument();
    expect(
      screen.getByRole('button', { name: '刷新状态' }),
    ).toBeInTheDocument();
  });

  it('does not offer acceptance for an INSTALL attempt', async () => {
    vi.mocked(getCurrentDsUpgrade).mockResolvedValue(
      response({ ...waiting, operationKind: 'INSTALL' }),
    );
    render(view());
    await screen.findByRole('button', { name: '刷新状态' });
    expect(
      screen.queryByRole('button', { name: '确认验收' }),
    ).not.toBeInTheDocument();
  });

  it('treats null as no record without showing an error or acceptance', async () => {
    vi.mocked(getCurrentDsUpgrade).mockResolvedValue(response(null));
    render(view());
    await waitFor(() =>
      expect(screen.queryByText('正在查询升级状态…')).not.toBeInTheDocument(),
    );
    expect(
      screen.queryByRole('button', { name: '确认验收' }),
    ).not.toBeInTheDocument();
    expect(screen.queryByText('升级状态获取失败')).not.toBeInTheDocument();
  });

  it('keeps a read failure visible and retries successfully', async () => {
    vi.mocked(getCurrentDsUpgrade).mockRejectedValueOnce(new Error('连接失败'));
    render(view());
    expect(await screen.findByText('连接失败')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: /重\s*试/ }));
    expect(
      await screen.findByRole('button', { name: '确认验收' }),
    ).toBeInTheDocument();
  });

  it('does not open a stale confirmation when the refreshed phase changed', async () => {
    vi.mocked(getCurrentDsUpgrade)
      .mockResolvedValueOnce(response(waiting))
      .mockResolvedValue(response(accepted));
    render(view());
    fireEvent.click(await screen.findByRole('button', { name: '确认验收' }));
    await waitFor(() =>
      expect(screen.queryByLabelText('DS 升级验收')).not.toBeInTheDocument(),
    );
    expect(screen.queryByText('升级验收通过')).not.toBeInTheDocument();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(confirmDsUpgradeAcceptance).not.toHaveBeenCalled();
  });

  it('shows real backend rejection, refreshes status and does not claim success or auto retry', async () => {
    vi.mocked(confirmDsUpgradeAcceptance).mockRejectedValue(
      new Error('DS 仍有等待或执行中的命令'),
    );
    render(view());
    await confirm();
    expect(
      await screen.findByText('DS 仍有等待或执行中的命令'),
    ).toBeInTheDocument();
    await waitFor(() => expect(getCurrentDsUpgrade).toHaveBeenCalledTimes(3));
    expect(refresh).not.toHaveBeenCalled();
    expect(confirmDsUpgradeAcceptance).toHaveBeenCalledTimes(1);
    expect(screen.queryByText('升级验收通过')).not.toBeInTheDocument();
    expect(screen.queryByText(/验收人：operator/)).not.toBeInTheDocument();
  });

  it('rejects a record from another instance', async () => {
    vi.mocked(getCurrentDsUpgrade).mockResolvedValue(
      response({ ...waiting, serviceInstanceId: 18 }),
    );
    render(view());
    expect(
      await screen.findByText('升级记录与当前服务实例不一致'),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole('button', { name: '确认验收' }),
    ).not.toBeInTheDocument();
  });

  it('ignores delayed reads from the previous route', async () => {
    const pending = deferred<ReturnType<typeof response>>();
    vi.mocked(getCurrentDsUpgrade)
      .mockReturnValueOnce(pending.promise as never)
      .mockResolvedValue(
        response({
          ...waiting,
          upgradeId: 'upgrade-18',
          serviceInstanceId: 18,
          sourceProgramVersion: '3.4.2',
        }),
      );
    const { rerender } = render(view());
    rerender(view(18));
    expect(await screen.findByText('3.4.2 → 3.4.3')).toBeInTheDocument();
    await act(async () => {
      pending.resolve(response(waiting));
    });
    expect(screen.queryByText('3.4.1 → 3.4.3')).not.toBeInTheDocument();
    await confirm();
    expect(confirmDsUpgradeAcceptance).toHaveBeenCalledWith(5, 'upgrade-18');
  });

  it('ignores a successful POST after unmount without refreshing an unrelated page', async () => {
    const pending = deferred<ReturnType<typeof response>>();
    vi.mocked(confirmDsUpgradeAcceptance).mockReturnValueOnce(
      pending.promise as never,
    );
    const { unmount } = render(view());
    await confirm();
    unmount();
    await act(async () => {
      pending.resolve(response(accepted));
    });
    expect(refresh).not.toHaveBeenCalled();
  });

  it('does not refresh the old service after navigation during the acceptance readback', async () => {
    const pending = deferred<ReturnType<typeof response>>();
    vi.mocked(getCurrentDsUpgrade)
      .mockResolvedValueOnce(response(waiting))
      .mockResolvedValueOnce(response(waiting))
      .mockReturnValueOnce(pending.promise as never)
      .mockResolvedValue(
        response({
          ...waiting,
          serviceInstanceId: 18,
          upgradeId: 'upgrade-18',
          sourceProgramVersion: '3.4.2',
        }),
      );
    const { rerender } = render(view());
    await confirm();
    await waitFor(() => expect(getCurrentDsUpgrade).toHaveBeenCalledTimes(3));
    rerender(view(18));
    expect(await screen.findByText('3.4.2 → 3.4.3')).toBeInTheDocument();
    await act(async () => {
      pending.resolve(response(accepted));
    });
    expect(refresh).not.toHaveBeenCalled();
    expect(screen.queryByText('升级验收通过')).not.toBeInTheDocument();
    expect(screen.queryByText(/验收人：operator/)).not.toBeInTheDocument();
  });

  it('distinguishes acceptance success from parent refresh failure', async () => {
    refresh.mockRejectedValueOnce(new Error('详情刷新失败'));
    render(view());
    const dialog = await openDialog();
    vi.mocked(getCurrentDsUpgrade).mockResolvedValue(response(accepted));
    fireEvent.click(within(dialog).getByRole('checkbox'));
    fireEvent.click(
      within(dialog).getByRole('button', { name: '确认通过验收' }),
    );
    expect(
      await screen.findByText(
        '验收已通过，但服务详情或侧栏刷新失败，请刷新页面',
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText(/验收人：operator/)).not.toBeInTheDocument();
    expect(
      screen.queryByRole('button', { name: '刷新状态' }),
    ).not.toBeInTheDocument();
    expect(screen.queryByText('升级验收通过')).not.toBeInTheDocument();
  });

  it('does not accept a successful envelope whose result is not SUCCEEDED', async () => {
    vi.mocked(confirmDsUpgradeAcceptance).mockResolvedValue(response(waiting));
    render(view());
    await confirm();
    expect(
      await screen.findByText('验收响应未确认成功，请刷新状态核实'),
    ).toBeInTheDocument();
    expect(refresh).not.toHaveBeenCalled();
  });
});

it('closes stale confirmation and reads back controls when polling observes an external phase change', async () => {
  const polledView = (phase: string) => (
    <ClusterContext.Provider
      value={{
        ...context(),
        serviceList: [
          { id: 17, dsUpgrade: { phase } },
        ] as DATASOPHON.ServiceInstanceInfo[],
      }}
    >
      <DsUpgradeAcceptance clusterId={5} instanceId={17} onAccepted={refresh} />
    </ClusterContext.Provider>
  );
  const view = render(polledView('AWAITING_ACCEPTANCE'));
  const dialog = await openDialog();
  fireEvent.click(within(dialog).getByRole('checkbox'));
  vi.mocked(getCurrentDsUpgrade).mockResolvedValue(response(accepted));
  view.rerender(polledView('SUCCEEDED'));
  await waitFor(() =>
    expect(screen.queryByLabelText('DS 升级验收')).not.toBeInTheDocument(),
  );
  expect(screen.queryByText('升级验收通过')).not.toBeInTheDocument();
  // happy-dom retains antd's leaving animation; even its old button must be inert.
  fireEvent.click(within(dialog).getByRole('button', { name: '确认通过验收' }));
  expect(
    screen.queryByRole('button', { name: '确认验收' }),
  ).not.toBeInTheDocument();
  expect(confirmDsUpgradeAcceptance).not.toHaveBeenCalled();
});
