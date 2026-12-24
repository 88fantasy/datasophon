import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import ServiceUpgradeWizard from './index';

const { api } = vi.hoisted(() => ({
  api: {
    candidates: vi.fn(),
    preview: vi.fn(),
    prepare: vi.fn(),
    execute: vi.fn(),
  },
}));

vi.mock('@umijs/max', () => ({
  useIntl: () => ({
    formatMessage: (
      { defaultMessage }: { defaultMessage: string },
      values?: Record<string, string | number>,
    ) =>
      defaultMessage.replace(/\{(\w+)\}/g, (_, key) =>
        String(values?.[key] ?? ''),
      ),
  }),
}));
vi.mock('@/services/serviceUpgrade', async (original) => ({
  ...(await original<typeof import('@/services/serviceUpgrade')>()),
  serviceUpgradeApi: () => api,
}));

const candidate = (
  frameServiceId: number,
  upgradeMode: string,
  version = '3.4.3',
) => ({
  frameServiceId,
  version,
  upgradeMode,
  requiresBackup: upgradeMode === 'STATEFUL_FULL_STOP',
  compatible: true,
});

function renderWizard() {
  return render(
    <ServiceUpgradeWizard
      clusterId={5}
      instanceId={17}
      onClose={vi.fn()}
      onPrepared={vi.fn()}
      onExecuted={vi.fn()}
    />,
  );
}

beforeEach(() => {
  vi.resetAllMocks();
});

describe('service upgrade wizard', () => {
  it('shows the retained value and the new default instead of the same value twice', async () => {
    api.candidates.mockResolvedValue({
      currentVersion: '3.4.1',
      candidates: [candidate(23, 'STATELESS_DIRECT')],
    });
    api.preview.mockResolvedValue({
      preserved: [],
      added: [],
      removed: [],
      changedDefaults: [
        {
          name: 'timeout',
          label: '超时',
          currentValue: '30',
          targetDefaultValue: '60',
          mergedValue: '30',
        },
      ],
      mergedParameters: [{ name: 'timeout', type: 'input', value: '30' }],
    });
    renderWizard();
    fireEvent.click(await screen.findByRole('radio'));
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    expect(await screen.findByText('现网保留值：30')).toBeInTheDocument();
    expect(screen.getByText('新版默认值：60')).toBeInTheDocument();
    expect(screen.queryByText('30 → 30')).not.toBeInTheDocument();
  });

  it('keeps sensitive changes visible by name only and submits just the ordinary edit', async () => {
    api.candidates.mockResolvedValue({
      currentVersion: '3.4.1',
      candidates: [candidate(23, 'STATELESS_DIRECT')],
    });
    api.preview.mockResolvedValue({
      preserved: [],
      added: [
        { name: 'apiToken', sensitive: true },
        { name: 'custom', sensitive: true, mergedValue: 'probe-value' },
        { name: 'port', mergedValue: '2181' },
      ],
      removed: [],
      changedDefaults: [],
      mergedParameters: ['apiToken', 'custom', 'port'].map((name) => ({
        name,
        type: 'input',
      })),
    });
    api.prepare.mockResolvedValue({
      clusterId: 5,
      serviceInstanceId: 17,
      phase: 'PREPARED',
      upgradeId: 'u',
    });
    api.execute.mockResolvedValue({ upgradeId: 'u', dagId: 'dag-1' });
    renderWizard();
    fireEvent.click(await screen.findByRole('radio'));
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    expect(await screen.findByText('apiToken')).toBeInTheDocument();
    expect(screen.getByText('custom')).toBeInTheDocument();
    expect(screen.queryByText('probe-value')).not.toBeInTheDocument();
    expect(screen.getAllByRole('textbox')).toHaveLength(1);
    fireEvent.change(screen.getByRole('textbox', { name: '调整 port' }), {
      target: { value: '2183' },
    });
    await waitFor(() =>
      expect(screen.getByRole('button', { name: '下一步' })).not.toHaveClass(
        'ant-btn-loading',
      ),
    );
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    fireEvent.click(screen.getByRole('checkbox', { name: '我已确认停机窗口' }));
    fireEvent.click(screen.getByRole('button', { name: '执行升级' }));
    await waitFor(() =>
      expect(api.prepare).toHaveBeenCalledWith(
        expect.objectContaining({ configOverrides: { port: '2183' } }),
      ),
    );
  });

  it('labels rolling stateful mode and leaves an unknown mode unchanged', async () => {
    api.candidates.mockResolvedValue({
      currentVersion: '1.0.0',
      candidates: [
        candidate(23, 'ROLLING_STATEFUL', '2.0.0'),
        candidate(24, 'CUSTOM_MODE', '2.1.0'),
      ],
    });
    renderWizard();
    expect(await screen.findByText('滚动有状态升级')).toBeInTheDocument();
    expect(screen.getByText('CUSTOM_MODE')).toBeInTheDocument();
  });

  it('resets drain, backup, and recoverability when the target version changes', async () => {
    api.candidates.mockResolvedValue({
      currentVersion: '3.4.1',
      candidates: [
        candidate(23, 'STATEFUL_FULL_STOP', '3.4.2'),
        candidate(24, 'STATEFUL_FULL_STOP', '3.4.3'),
      ],
    });
    api.preview.mockResolvedValue({
      preserved: [],
      added: [],
      removed: [],
      changedDefaults: [],
      mergedParameters: [],
    });
    renderWizard();
    const radios = await screen.findAllByRole('radio');
    fireEvent.click(radios[0]);
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    await screen.findByText('保留现网配置');
    await waitFor(() =>
      expect(screen.getByRole('button', { name: '下一步' })).not.toHaveClass(
        'ant-btn-loading',
      ),
    );
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    fireEvent.click(screen.getByRole('checkbox', { name: /已排空业务调度/ }));
    fireEvent.change(screen.getByRole('textbox', { name: '备份引用' }), {
      target: { value: 'backup-17' },
    });
    fireEvent.click(screen.getByRole('checkbox', { name: /备份可恢复/ }));
    fireEvent.click(screen.getByRole('button', { name: '上一步' }));
    fireEvent.click(screen.getByRole('button', { name: '上一步' }));
    fireEvent.click(screen.getAllByRole('radio')[1]);
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    await screen.findByText('保留现网配置');
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    expect(
      screen.getByRole('checkbox', { name: /已排空业务调度/ }),
    ).not.toBeChecked();
    expect(screen.getByRole('textbox', { name: '备份引用' })).toHaveValue('');
    expect(
      screen.getByRole('checkbox', { name: /备份可恢复/ }),
    ).not.toBeChecked();
  });
});
