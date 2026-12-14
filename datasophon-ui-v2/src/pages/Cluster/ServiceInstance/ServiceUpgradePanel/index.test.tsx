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
import type { UpgradeStatus } from '@/services/serviceUpgrade';
import ServiceUpgradePanel from './index';

const { api, user, push } = vi.hoisted(() => ({
  api: {
    current: vi.fn(),
    candidates: vi.fn(),
    preview: vi.fn(),
    prepare: vi.fn(),
    execute: vi.fn(),
    action: vi.fn(),
    reconcile: vi.fn(),
  },
  user: {
    userid: 7,
    name: 'manager',
    email: 'manager@example.test',
    access: 'user',
  },
  push: vi.fn(),
}));

vi.mock('@umijs/max', () => ({
  history: { push },
  useModel: () => ({ initialState: { currentUser: user } }),
  useIntl: () => ({
    formatMessage: (
      { defaultMessage }: { defaultMessage: string },
      values?: Record<string, string>,
    ) => defaultMessage.replace(/\{(\w+)\}/g, (_, key) => values?.[key] ?? ''),
  }),
}));
vi.mock('@/services/serviceUpgrade', async (original) => ({
  ...(await original<typeof import('@/services/serviceUpgrade')>()),
  serviceUpgradeApi: () => api,
}));

const service = {
  id: 17,
  clusterId: 5,
  serviceName: 'DS',
  upgradeAvailable: true,
  latestAvailableVersion: '3.4.3',
} as DATASOPHON.ServiceInstanceInfo;
const waiting: UpgradeStatus = {
  clusterId: 5,
  serviceInstanceId: 17,
  upgradeId: 'u',
  phase: 'AWAITING_ACCEPTANCE',
  operationKind: 'UPGRADE',
  upgradeMode: 'STATEFUL_FULL_STOP',
  commandId: 'cmd',
  configRestricted: true,
  backupReference: 'backup-17',
  schemaFingerprint: 'schema-17',
  sourceProgramVersion: '3.4.1',
  targetProgramVersion: '3.4.3',
};
const restored = { ...waiting, phase: 'ROLLBACK_WAIT_BACKUP_RESTORE' };
const pending: UpgradeStatus = {
  ...waiting,
  phase: 'PREPARED',
  commandId: undefined,
};

function view(
  managers = [7],
  current = service,
  onRefresh = vi.fn(async () => {}),
) {
  return (
    <ClusterContext.Provider
      value={{
        clusterId: 5,
        clusterInfo: {
          id: 5,
          archType: 'physical',
          clusterManagerList: managers.map((id) => ({
            id,
            username: 'manager',
          })),
        } as DATASOPHON.ClusterInfo,
      }}
    >
      <ServiceUpgradePanel service={current} onRefresh={onRefresh} />
    </ClusterContext.Provider>
  );
}
const button = (name: string) => screen.getByRole('button', { name });
const click = (name: string) => fireEvent.click(button(name));
const check = (name: string | RegExp) =>
  fireEvent.click(screen.getByRole('checkbox', { name }));
async function progress(action: string) {
  click('升级进度');
  return screen.findByRole('button', { name: action });
}

beforeEach(() => {
  vi.resetAllMocks();
  api.current.mockResolvedValue(null);
});

describe('service upgrade controls', () => {
  it('hides operations and makes no status request for a different cluster manager', () => {
    render(view([8]));
    expect(screen.queryByText('升级进度')).not.toBeInTheDocument();
    expect(api.current).not.toHaveBeenCalled();
  });

  it.each([
    'STATELESS_DIRECT',
    'STATEFUL_FULL_STOP',
  ] as const)('prepares and executes the %s wizard with the required evidence', async (mode) => {
    api.candidates.mockResolvedValue({
      currentVersion: '3.4.1',
      candidates: [
        {
          frameServiceId: 23,
          version: '3.4.3',
          upgradeMode: mode,
          requiresBackup: mode === 'STATEFUL_FULL_STOP',
          compatible: true,
        },
      ],
    });
    api.preview.mockResolvedValue({
      preserved: [
        { name: 'tuning', currentValue: 'custom', mergedValue: 'custom' },
      ],
      added: [{ name: 'workers', mergedValue: 4 }],
      removed: [{ name: 'old' }],
      changedDefaults: [],
      mergedParameters: [{ name: 'workers', type: 'slider', value: 4 }],
    });
    api.prepare.mockResolvedValue({ ...pending, upgradeMode: mode });
    api.execute.mockImplementation(async () => {
      api.current.mockResolvedValue({ ...waiting, upgradeMode: mode });
      return {
        upgradeId: 'u',
        serviceInstanceId: 17,
        commandId: 'cmd',
        dagId: 'dag-1',
      };
    });

    render(view());
    fireEvent.click(await screen.findByRole('button', { name: '升级服务' }));
    fireEvent.click(await screen.findByRole('radio'));
    click('下一步');
    await screen.findByText('保留现网配置');
    expect(screen.getByText('custom → custom')).toBeInTheDocument();
    expect(screen.getByText('old')).toBeInTheDocument();
    const workers = screen.getByRole('spinbutton', { name: '调整 workers' });
    fireEvent.change(workers, { target: { value: '' } });
    expect(workers).toHaveValue(null);
    fireEvent.change(workers, { target: { value: ' ' } });
    expect(workers).not.toHaveValue(4);
    fireEvent.change(workers, { target: { value: '8' } });
    await waitFor(() =>
      expect(button('下一步')).not.toHaveClass('ant-btn-loading'),
    );
    click('下一步');

    expect(button('执行升级')).toBeDisabled();
    if (mode === 'STATEFUL_FULL_STOP') {
      check(/已排空业务调度/);
      expect(button('执行升级')).toBeDisabled();
      fireEvent.change(screen.getByRole('textbox', { name: '备份引用' }), {
        target: { value: 'backup-17' },
      });
      check(/验证备份可恢复/);
    } else {
      expect(
        screen.queryByRole('textbox', { name: '备份引用' }),
      ).not.toBeInTheDocument();
      check('我已确认停机窗口');
    }
    click('执行升级');
    await screen.findByText('阶段：升级待验收');
    expect(api.prepare).toHaveBeenCalledWith({
      serviceInstanceId: 17,
      targetFrameServiceId: 23,
      schedulingDrained: true,
      configOverrides: { workers: 8 },
      ...(mode === 'STATEFUL_FULL_STOP'
        ? { backupReference: 'backup-17', backupRecoverabilityConfirmed: true }
        : {}),
    });
    expect(api.execute).toHaveBeenCalledExactlyOnceWith('u');
    click('查看 DAG 进度');
    expect(push).toHaveBeenCalledWith('/cluster/5/dag/dag-1');
  });

  it('keeps acceptance errors in the open dialog and prevents repeat submission in flight', async () => {
    api.current.mockResolvedValue(waiting);
    let reject: (error: Error) => void = () => {};
    api.action.mockReturnValue(
      new Promise((_resolve, fail) => {
        reject = fail;
      }),
    );
    render(view());
    fireEvent.click(await progress('确认验收'));
    check(/已核验业务/);
    click('确认');
    await waitFor(() => expect(api.action).toHaveBeenCalledTimes(1));
    click('确认');
    expect(api.action).toHaveBeenCalledTimes(1);
    await act(async () => reject(new Error('验收校验未通过')));
    const dialog = screen
      .getByRole('checkbox', { name: /已核验业务/ })
      .closest<HTMLElement>('[role="dialog"]');
    expect(dialog).not.toBeNull();
    expect(
      within(dialog as HTMLElement).getByText('验收校验未通过'),
    ).toBeInTheDocument();
  });

  it('refreshes service details only after the server confirms acceptance', async () => {
    api.current.mockResolvedValue(waiting);
    api.action.mockImplementation(async () => {
      const accepted = { ...waiting, phase: 'SUCCEEDED' };
      api.current.mockResolvedValue(accepted);
      return accepted;
    });
    const refresh = vi.fn(async () => {});
    render(view([7], service, refresh));
    fireEvent.click(await progress('确认验收'));
    check(/已核验业务/);
    click('确认');
    await screen.findByText('阶段：升级验收通过');
    expect(api.action).toHaveBeenCalledExactlyOnceWith(
      'u',
      'acceptance-confirmation',
      undefined,
    );
    expect(refresh).toHaveBeenCalledTimes(1);
    await waitFor(() =>
      expect(
        screen.queryByRole('checkbox', { name: /已核验业务/ }),
      ).not.toBeInTheDocument(),
    );
  });

  it.each([
    [pending, '取消未执行的升级', 'cancel', 'CANCELLED'],
    [
      { ...waiting, upgradeMode: 'STATELESS_DIRECT' },
      '恢复旧版并启动',
      'rollback/execute',
      'ROLLED_BACK',
    ],
  ] as const)('submits only the selected recovery operation %s', async (status, label, action, phase) => {
    api.current.mockResolvedValue(status);
    api.action.mockImplementation(async () => {
      const next = { ...status, phase };
      api.current.mockResolvedValue(next);
      return next;
    });
    render(view());
    fireEvent.click(await progress(label));
    expect(button('确认')).toBeDisabled();
    check(/我已确认并同意/);
    click('确认');
    await waitFor(() =>
      expect(api.action).toHaveBeenCalledExactlyOnceWith(
        'u',
        action,
        undefined,
      ),
    );
  });

  it('rechecks attempt identity before acceptance and never sends a stale action', async () => {
    api.current.mockResolvedValue(waiting);
    render(view());
    fireEvent.click(await progress('确认验收'));
    api.current.mockResolvedValue({ ...waiting, upgradeId: 'new-u' });
    check(/已核验业务/);
    click('确认');
    expect(
      await screen.findByText('升级状态已变化，请重新检查后再操作'),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole('checkbox', { name: /已核验业务/ }),
    ).not.toBeInTheDocument();
    expect(api.action).not.toHaveBeenCalled();
  });

  it('takes each stateful rollback step only after separate confirmation and uses the original backup', async () => {
    api.current.mockResolvedValue(waiting);
    api.action.mockImplementation(async (_id: string, action: string) => {
      const next =
        action === 'rollback/stop-confirmation'
          ? restored
          : { ...restored, phase: 'ROLLED_BACK' };
      api.current.mockResolvedValue(next);
      return next;
    });
    const refresh = vi.fn(async () => {});
    render(view([7], service, refresh));
    fireEvent.click(await progress('停止新版并确认迁移静默'));
    check(/我已确认并同意/);
    click('确认');
    await screen.findByText('schema-17');
    expect(screen.getByText('backup-17')).toBeInTheDocument();
    expect(button('确认')).toBeDisabled();
    expect(api.action).toHaveBeenCalledExactlyOnceWith(
      'u',
      'rollback/stop-confirmation',
      undefined,
    );
    check(/我已确认并同意/);
    click('确认');
    await screen.findByText('阶段：已回滚');
    expect(api.action).toHaveBeenLastCalledWith(
      'u',
      'rollback/restore-confirmation',
      'backup-17',
    );
    expect(refresh).toHaveBeenCalledTimes(2);
  });

  it.each([
    'ROLLBACK_RESTORING_NODES',
    'ROLLBACK_STARTING_OLD',
  ])('keeps stateful backup confirmation available while %s is in progress', async (phase) => {
    api.current.mockResolvedValue({ ...restored, phase });
    render(view());
    expect(await progress('确认已恢复同一备份并启动旧版')).toBeInTheDocument();
  });

  it.each([
    'ROLLBACK_STOPPING_TARGET',
    'ROLLBACK_RESTORING_NODES',
    'ROLLBACK_STARTING_OLD',
  ])('keeps stateless rollback available during %s', async (phase) => {
    api.current.mockResolvedValue({
      ...waiting,
      upgradeMode: 'STATELESS_DIRECT',
      phase,
    });
    render(view());
    expect(await progress('恢复旧版并启动')).toBeInTheDocument();
  });

  it('cancels a prepared upgrade that already has a command id', async () => {
    const prepared = { ...pending, commandId: 'cmd-1' };
    api.current.mockResolvedValue(prepared);
    api.action.mockImplementation(async () => {
      const next = { ...prepared, phase: 'CANCELLED' as const };
      api.current.mockResolvedValue(next);
      return next;
    });
    render(view());
    fireEvent.click(await progress('取消未执行的升级'));
    check(/我已确认并同意/);
    click('确认');
    await waitFor(() =>
      expect(api.action).toHaveBeenCalledExactlyOnceWith(
        'u',
        'cancel',
        undefined,
      ),
    );
  });

  it.each([
    'AWAITING_ACCEPTANCE',
    'MIGRATING_SCHEMA',
  ])('reconciles %s immediately when a command is bound', async (phase) => {
    const current = { ...waiting, phase, commandId: 'cmd-1' };
    api.current.mockResolvedValue(current);
    api.reconcile.mockResolvedValue({
      attempt: current,
      reconciled: true,
      commandId: 'cmd-1',
      checks: [],
    });
    render(view());
    fireEvent.click(await progress('核对中断状态'));
    check(/已确认该命令已中断/);
    click('确认');
    await waitFor(() =>
      expect(api.reconcile).toHaveBeenCalledExactlyOnceWith('u', 'cmd-1'),
    );
  });

  it.each([
    ['FAILED', 'cmd'],
    ['STOPPING_OPERATOR', 'operator-stop'],
  ])('shows recovery identity read-only while reconciling %s with its lifecycle command', async (phase, commandId) => {
    const current = {
      ...waiting,
      phase,
      operatorStopCommandId: 'operator-stop',
      recoveryCommandId: 'recovery-only',
    };
    api.current.mockResolvedValue(current);
    api.reconcile.mockResolvedValue({
      attempt: current,
      reconciled: true,
      commandId,
      checks: [],
    });
    render(view());
    const reconcile = await progress('核对中断状态');
    expect(
      await screen.findByText('恢复命令：recovery-only'),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole('button', { name: /recovery-only/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole('textbox', { name: /恢复命令/ }),
    ).not.toBeInTheDocument();
    fireEvent.click(reconcile);
    check(/已确认该命令已中断/);
    click('确认');
    await waitFor(() =>
      expect(api.reconcile).toHaveBeenCalledExactlyOnceWith('u', commandId),
    );
  });

  it('omits recovery diagnostics when no recovery identity was allocated', async () => {
    api.current.mockResolvedValue(waiting);
    render(view());
    await progress('确认验收');
    expect(screen.queryByText(/恢复命令/)).not.toBeInTheDocument();
  });

  it('drops a dialog error when the dialog is cancelled and keeps an incomplete reconcile until the drawer closes', async () => {
    api.current.mockResolvedValue(waiting);
    api.action.mockRejectedValue(new Error('验收校验未通过'));
    render(view());
    fireEvent.click(await progress('确认验收'));
    check(/已核验业务/);
    click('确认');
    expect(await screen.findByText('验收校验未通过')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: /取\s*消/ }));
    await waitFor(() =>
      expect(screen.queryByText('验收校验未通过')).not.toBeInTheDocument(),
    );

    api.reconcile.mockResolvedValue({
      attempt: waiting,
      reconciled: false,
      commandId: 'cmd',
      checks: [],
    });
    fireEvent.click(
      await screen.findByRole('button', { name: '核对中断状态' }),
    );
    check(/已确认该命令已中断/);
    click('确认');
    expect(
      await screen.findByText('中断核对未完成，请检查未通过项'),
    ).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Close' }));
    await waitFor(() =>
      expect(
        screen.queryByText('中断核对未完成，请检查未通过项'),
      ).not.toBeInTheDocument(),
    );
    click('升级进度');
    expect(
      screen.queryByText('中断核对未完成，请检查未通过项'),
    ).not.toBeInTheDocument();
  });

  it('shows incomplete reconciliation evidence for the bound command', async () => {
    const failed = { ...waiting, phase: 'INDETERMINATE' };
    api.current.mockResolvedValue(failed);
    api.reconcile.mockResolvedValue({
      attempt: failed,
      reconciled: false,
      commandId: 'cmd',
      checks: [
        {
          operation: 'REVOKE_COMMAND',
          hostname: 'ddh-01',
          verified: false,
          result: 'INDETERMINATE',
        },
      ],
    });
    render(view());
    fireEvent.click(await progress('核对中断状态'));
    check(/已确认该命令已中断/);
    click('确认');
    expect(
      await screen.findByText('中断核对未完成，请检查未通过项'),
    ).toBeInTheDocument();
    expect(screen.getByText('未核实')).toBeInTheDocument();
    expect(api.reconcile).toHaveBeenCalledExactlyOnceWith('u', 'cmd');
  });

  it('does not execute a prepared upgrade after leaving its service', async () => {
    api.candidates.mockResolvedValue({
      currentVersion: '1',
      candidates: [
        {
          frameServiceId: 23,
          version: '2',
          upgradeMode: 'STATELESS_DIRECT',
          compatible: true,
        },
      ],
    });
    api.preview.mockResolvedValue({
      preserved: [],
      added: [],
      removed: [],
      changedDefaults: [],
      mergedParameters: [],
    });
    let resolve: (status: UpgradeStatus) => void = () => {};
    api.prepare.mockReturnValue(
      new Promise((done) => {
        resolve = done;
      }),
    );
    const page = render(view());
    fireEvent.click(await screen.findByRole('button', { name: '升级服务' }));
    fireEvent.click(await screen.findByRole('radio'));
    click('下一步');
    await screen.findByText('保留现网配置');
    await waitFor(() =>
      expect(button('下一步')).not.toHaveClass('ant-btn-loading'),
    );
    click('下一步');
    check('我已确认停机窗口');
    click('执行升级');
    page.rerender(
      view([7], {
        ...service,
        id: 18,
        serviceName: 'HDFS',
        upgradeAvailable: false,
      }),
    );
    await act(async () => resolve(pending));
    expect(api.execute).not.toHaveBeenCalled();
    expect(api.current).not.toHaveBeenCalledWith(18);
  });

  it.each([
    'PREPARED',
    'INSTALLING_TARGET',
    'FAILED',
    'INDETERMINATE',
  ])('offers close-failed-install while an install command is in %s', async (phase) => {
    api.current.mockResolvedValue({
      ...waiting,
      operationKind: 'INSTALL',
      phase,
      commandId: 'cmd',
    });
    render(view());
    expect(await progress('收口失败的新装尝试')).toBeInTheDocument();
  });

  it('hides close-failed-install when the failed install has no command', async () => {
    api.current.mockResolvedValue({
      ...waiting,
      operationKind: 'INSTALL',
      phase: 'FAILED',
      commandId: undefined,
    });
    render(view());
    click('升级进度');
    await screen.findByText(/阶段：/);
    expect(
      screen.queryByRole('button', { name: '收口失败的新装尝试' }),
    ).not.toBeInTheDocument();
  });

  it('sends cleanup confirmation and a reason when closing a failed install', async () => {
    const installing = {
      ...waiting,
      operationKind: 'INSTALL',
      phase: 'INSTALLING_TARGET',
      commandId: 'cmd',
    };
    api.current.mockResolvedValue(installing);
    api.action.mockImplementation(async () => {
      const next = { ...installing, phase: 'CANCELLED' };
      api.current.mockResolvedValue(next);
      return next;
    });
    render(view());
    fireEvent.click(await progress('收口失败的新装尝试'));
    check(/我已确认并同意/);
    expect(button('确认')).toBeDisabled();
    fireEvent.click(screen.getByRole('checkbox', { name: /现场目录/ }));
    fireEvent.change(screen.getByRole('textbox', { name: '清理说明' }), {
      target: { value: 'removed staged files and dropped the empty schema' },
    });
    expect(button('确认')).toBeEnabled();
    click('确认');
    await waitFor(() =>
      expect(api.action).toHaveBeenCalledExactlyOnceWith(
        'u',
        'close-failed-install',
        {
          cleanupConfirmed: true,
          cleanupReason: 'removed staged files and dropped the empty schema',
        },
      ),
    );
  });

  it.each(['CONFIGURING_TARGET', 'STARTING_TARGET'])(
    'closes an interrupted install from %s after confirming cleanup',
    async (phase) => {
      const installing = {
        ...waiting,
        operationKind: 'INSTALL' as const,
        phase,
        commandId: 'cmd',
      };
      api.current.mockResolvedValue(installing);
      api.action.mockImplementation(async () => {
        const next = { ...installing, phase: 'CANCELLED' };
        api.current.mockResolvedValue(next);
        return next;
      });
      render(view());
      fireEvent.click(await progress('收口失败的新装尝试'));
      check(/我已确认并同意/);
      fireEvent.click(screen.getByRole('checkbox', { name: /现场目录/ }));
      fireEvent.change(screen.getByRole('textbox', { name: '清理说明' }), {
        target: { value: 'removed the interrupted install directory' },
      });
      click('确认');
      await waitFor(() =>
        expect(api.action).toHaveBeenCalledExactlyOnceWith(
          'u',
          'close-failed-install',
          {
            cleanupConfirmed: true,
            cleanupReason: 'removed the interrupted install directory',
          },
        ),
      );
    },
  );

  it('reloads the mounted upgrade panel when a background tab becomes visible', async () => {
    const hidden = Object.getOwnPropertyDescriptor(document, 'hidden');
    api.current.mockResolvedValue(waiting);
    render(view());
    await waitFor(() => expect(api.current).toHaveBeenCalledTimes(1));
    try {
      Object.defineProperty(document, 'hidden', {
        configurable: true,
        get: () => true,
      });
      document.dispatchEvent(new Event('visibilitychange'));
      expect(api.current).toHaveBeenCalledTimes(1);
      Object.defineProperty(document, 'hidden', {
        configurable: true,
        get: () => false,
      });
      document.dispatchEvent(new Event('visibilitychange'));
      await waitFor(() => expect(api.current).toHaveBeenCalledTimes(2));
    } finally {
      if (hidden) Object.defineProperty(document, 'hidden', hidden);
    }
  });

  it('loads a hidden upgrade tab when it becomes visible and stops after unmount', async () => {
    const hidden = Object.getOwnPropertyDescriptor(document, 'hidden');
    let concealed = true;
    Object.defineProperty(document, 'hidden', {
      configurable: true,
      get: () => concealed,
    });
    api.current.mockResolvedValue(waiting);
    try {
      const page = render(view());
      expect(api.current).not.toHaveBeenCalled();
      concealed = false;
      document.dispatchEvent(new Event('visibilitychange'));
      await waitFor(() => expect(api.current).toHaveBeenCalledTimes(1));
      page.unmount();
      document.dispatchEvent(new Event('visibilitychange'));
      expect(api.current).toHaveBeenCalledTimes(1);
    } finally {
      if (hidden) Object.defineProperty(document, 'hidden', hidden);
    }
  });

  it('does not reload while the upgrade wizard is open', async () => {
    api.current.mockResolvedValue(null);
    api.candidates.mockResolvedValue({ currentVersion: '3.4.1', candidates: [] });
    render(view());
    fireEvent.click(await screen.findByRole('button', { name: '升级服务' }));
    await screen.findByRole('dialog');
    await waitFor(() => expect(api.current).toHaveBeenCalledTimes(1));
    document.dispatchEvent(new Event('visibilitychange'));
    expect(api.current).toHaveBeenCalledTimes(1);
  });

  it('does not reload while a recovery confirmation dialog is open', async () => {
    api.current.mockResolvedValue(waiting);
    render(view());
    fireEvent.click(await progress('停止新版并确认迁移静默'));
    await waitFor(() => expect(api.current).toHaveBeenCalled());
    const calls = api.current.mock.calls.length;
    document.dispatchEvent(new Event('visibilitychange'));
    expect(api.current).toHaveBeenCalledTimes(calls);
  });

  it('clears a rollback error when stepping back', async () => {
    api.current.mockResolvedValue(waiting);
    api.action.mockRejectedValue(new Error('回滚被拒绝'));
    render(view());
    fireEvent.click(await progress('停止新版并确认迁移静默'));
    check(/我已确认并同意/);
    click('确认');
    expect(await screen.findByText('回滚被拒绝')).toBeInTheDocument();
    click('上一步');
    expect(screen.queryByText('回滚被拒绝')).not.toBeInTheDocument();
  });

  it('closes rollback confirmation when the attempt changes before submit', async () => {
    api.current.mockResolvedValue(waiting);
    render(view());
    fireEvent.click(await progress('停止新版并确认迁移静默'));
    api.current.mockResolvedValue({ ...waiting, upgradeId: 'other' });
    check(/我已确认并同意/);
    click('确认');
    expect(
      await screen.findByText('升级状态已变化，请重新检查后再操作'),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole('button', { name: '上一步' }),
    ).not.toBeInTheDocument();
  });

  it('drops reconcile evidence when the progress drawer closes', async () => {
    const failed = { ...waiting, phase: 'INDETERMINATE' };
    api.current.mockResolvedValue(failed);
    api.reconcile.mockResolvedValue({
      attempt: failed,
      reconciled: false,
      commandId: 'cmd',
      checks: [
        {
          operation: 'REVOKE_COMMAND',
          hostname: 'ddh-01',
          verified: false,
          result: 'INDETERMINATE',
        },
      ],
    });
    render(view());
    fireEvent.click(await progress('核对中断状态'));
    check(/已确认该命令已中断/);
    click('确认');
    expect(await screen.findByText('未核实')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Close' }));
    click('升级进度');
    expect(screen.queryByText('未核实')).not.toBeInTheDocument();
  });
});
