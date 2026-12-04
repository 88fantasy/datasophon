import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { request } from '@umijs/max';
import { useState } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { saveServiceConfig } from '@/services/addService';
import StepConfig from './StepConfig';
import StepSelectService from './StepSelectService';

vi.mock('@umijs/max', () => ({
  request: vi.fn(),
  useIntl: () => ({
    formatMessage: ({ id }: { id: string }, values?: { service?: string }) =>
      values?.service ?? id,
  }),
}));

vi.mock('@/pages/Cluster/ServiceInstance/Setting/ConfigForm', () => ({
  default: () => <div />,
}));

vi.mock('@/pages/Cluster/ServiceInstance/Setting/configTransform', () => ({
  invokeHandleTemplateData: (config: DATASOPHON.ConfigField[]) => config,
}));

const manifest = { deployFileId: 1, contentDecodePasswd: '' };
const latest: DATASOPHON.FrameService = {
  serviceName: 'COLLECTOR',
  id: 11,
  serviceVersion: '1.1',
  selected: true,
  availableVersions: [
    { frameServiceId: 11, serviceVersion: '1.1', isLatest: true },
    { frameServiceId: 10, serviceVersion: '1.0', isLatest: false },
  ],
};

describe('initial installation version', () => {
  beforeEach(() => vi.clearAllMocks());

  it('starts with the latest version and updates the selected ID when switching versions', async () => {
    vi.mocked(request).mockResolvedValue({ data: [latest] });
    const changed = vi.fn();

    function Controlled({ active }: { active: boolean }) {
      const [value, setValue] = useState<DATASOPHON.FrameService[]>([]);
      return (
        <StepSelectService
          clusterId={5}
          manifest={manifest}
          active={active}
          value={value}
          onChange={(rows) => {
            changed(rows);
            setValue(rows);
          }}
        />
      );
    }

    const { rerender } = render(<Controlled active />);
    const select = await screen.findByRole('combobox', { name: 'COLLECTOR' });
    expect(changed).toHaveBeenLastCalledWith([latest]);
    expect(screen.getByText('1.1')).toBeVisible();

    fireEvent.mouseDown(select);
    fireEvent.click(await screen.findByText('1.0'));
    expect(changed).toHaveBeenLastCalledWith([
      expect.objectContaining({ id: 10, serviceVersion: '1.0' }),
    ]);

    rerender(<Controlled active={false} />);
    rerender(<Controlled active />);
    expect(changed).toHaveBeenLastCalledWith([
      expect.objectContaining({ id: 10, serviceVersion: '1.0' }),
    ]);
    expect(request).toHaveBeenCalledTimes(1);
  });

  it('does not expose a version switch for an installed service', async () => {
    vi.mocked(request).mockResolvedValue({
      data: [{ ...latest, installed: true }],
    });
    const changed = vi.fn();
    render(
      <StepSelectService
        clusterId={5}
        manifest={manifest}
        active
        value={[]}
        onChange={changed}
      />,
    );
    expect(await screen.findByText('1.1')).toBeVisible();
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(changed).toHaveBeenLastCalledWith([]);
  });

  it('reads the configuration for the selected ID and includes that ID in the save payload', async () => {
    vi.mocked(request).mockResolvedValue({ data: [] });
    const raw = { current: {} };
    render(
      <StepConfig
        clusterId={5}
        services={[{ ...latest, id: 10, serviceVersion: '1.0' }]}
        active
        rawConfigMapRef={raw}
      />,
    );
    await waitFor(() => expect(raw.current).toEqual({ 10: [] }));
    expect(request).toHaveBeenCalledWith(
      '/cluster/5/add-service/config-from-ddl',
      {
        method: 'GET',
        params: { serviceName: 'COLLECTOR', frameServiceId: 10 },
      },
    );

    const data = {
      serviceName: 'COLLECTOR',
      serviceConfig: [],
      frameServiceId: 10,
    };
    await saveServiceConfig(5, data);
    expect(request).toHaveBeenLastCalledWith(
      '/cluster/5/add-service/save-config',
      {
        method: 'POST',
        data,
      },
    );
  });
});
