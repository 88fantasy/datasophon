import { render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import ServiceUpgradePhaseTag from '@/components/ServiceUpgradePhaseTag';
import ServiceInfoHeader from './ServiceInfoHeader';

vi.mock('@umijs/max', () => ({
  useIntl: () => ({
    formatMessage: (
      { defaultMessage }: { defaultMessage: string },
      values?: Record<string, string>,
    ) => defaultMessage.replace(/\{(\w+)\}/g, (_, key) => values?.[key] ?? ''),
  }),
}));

const upgradeSummary = {
  upgradeId: 'upgrade-17',
  upgradeMode: 'STATEFUL_FULL_STOP',
  phase: 'AWAITING_ACCEPTANCE',
  operationKind: 'UPGRADE',
  sourceProgramVersion: '3.4.1',
  targetProgramVersion: '3.4.3',
  observedSchemaVersion: '3.4.3',
  configRestricted: true,
  updateTime: '2026-11-29 12:00:00',
} satisfies DATASOPHON.ServiceUpgradeSummary;

const service = {
  id: 17,
  clusterId: 5,
  serviceName: 'DS',
  serviceStateCode: 2,
  registeredProgramVersion: '3.4.1',
  serviceUpgrade: upgradeSummary,
} as DATASOPHON.ServiceInstanceInfo;

describe('service info header', () => {
  it.each([
    'INSTALL',
    'UPGRADE',
  ] as const)('places %s completion time after the version', (type) => {
    render(
      <ServiceInfoHeader
        service={{
          ...service,
          label: 'DolphinScheduler',
          registeredProgramVersion: '3.4.3',
          versionTimeType: type,
          versionTime: '2026-11-29 20:39:58',
        }}
      />,
    );
    const version = screen.getByText('v3.4.3');
    const time = screen.getByText(
      `${type === 'UPGRADE' ? '升级' : '安装'}时间：2026-11-29 20:39:58`,
    );
    expect(
      version.compareDocumentPosition(time) & Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy();
    expect(screen.getByText('DolphinScheduler')).toBeInTheDocument();
  });
  it('shows a common header for other physical services and keeps absent time unknown', () => {
    render(
      <ServiceInfoHeader
        service={{
          ...service,
          serviceName: 'HDFS',
          label: 'HDFS',
          registeredProgramVersion: '3.3.6',
          serviceUpgrade: null,
        }}
      />,
    );
    expect(screen.getByText('v3.3.6')).toBeInTheDocument();
    expect(screen.getByText('安装/升级时间：未知')).toBeInTheDocument();
    expect(
      screen.queryByText(/升级版本|schema|升级记录更新/),
    ).not.toBeInTheDocument();
  });

  it.each([
    false,
    true,
  ])('hides the completed upgrade phase when compact=%s', (compact) => {
    render(
      <ServiceUpgradePhaseTag
        phase="SUCCEEDED"
        operationKind="UPGRADE"
        compact={compact}
      />,
    );
    expect(screen.queryByText('升级验收通过')).not.toBeInTheDocument();
  });

  it('shows runtime, registered and target versions separately for a viewer without an acceptance action', () => {
    render(<ServiceInfoHeader service={service} />);
    expect(screen.getByText('运行状态：运行正常')).toBeInTheDocument();
    expect(screen.getByText('升级待验收')).toHaveClass('ant-tag-orange');
    expect(screen.getByText('v3.4.1')).toBeInTheDocument();
    expect(screen.getByText('升级版本：3.4.1 → 3.4.3')).toBeInTheDocument();
    expect(screen.getByText('已观测 schema：3.4.3')).toBeInTheDocument();
    expect(
      screen.getByText('升级记录更新于：2026-11-29 12:00:00'),
    ).toBeInTheDocument();
    expect(screen.getByText(/确认后将更新平台登记版本/)).toBeInTheDocument();
    expect(screen.queryByRole('button')).not.toBeInTheDocument();
    expect(
      screen.queryByText(/已核验运行版本|检测时间/),
    ).not.toBeInTheDocument();
  });
  it.each([
    'UPGRADE',
    'INSTALL',
  ] as const)('hides completed upgrade details while preserving completed %s service information', (operationKind) => {
    render(
      <ServiceInfoHeader
        service={{
          ...service,
          registeredProgramVersion: '3.4.3',
          versionTimeType: operationKind,
          versionTime: '2026-11-29 20:39:58',
          serviceUpgrade: {
            ...upgradeSummary,
            operationKind,
            phase: 'SUCCEEDED',
            configRestricted: false,
          },
        }}
      />,
    );
    expect(screen.getByText('v3.4.3')).toBeInTheDocument();
    expect(screen.getByText('运行状态：运行正常')).toBeInTheDocument();
    expect(
      screen.getByText(
        `${operationKind === 'UPGRADE' ? '升级' : '安装'}时间：2026-11-29 20:39:58`,
      ),
    ).toBeInTheDocument();
    if (operationKind === 'UPGRADE') {
      expect(
        screen.queryByText(/升级版本|已观测 schema|升级记录更新于/),
      ).not.toBeInTheDocument();
    } else {
      expect(screen.getByText('安装完成')).toBeInTheDocument();
      expect(screen.getByText('安装版本：3.4.1 → 3.4.3')).toBeInTheDocument();
    }
  });
  it('keeps runtime errors visible alongside pending acceptance and removes restriction after acceptance', () => {
    const view = render(
      <ServiceInfoHeader service={{ ...service, serviceStateCode: 4 }} />,
    );
    expect(screen.getByText('运行状态：存在异常')).toBeInTheDocument();
    expect(screen.getByText('升级待验收')).toBeInTheDocument();
    view.rerender(
      <ServiceInfoHeader
        service={{
          ...service,
          registeredProgramVersion: '3.4.3',
          serviceUpgrade: {
            ...upgradeSummary,
            operationKind: 'UPGRADE',
            phase: 'SUCCEEDED',
            configRestricted: false,
          },
        }}
      />,
    );
    expect(screen.getByText('v3.4.3')).toBeInTheDocument();
    expect(screen.queryByText('升级验收通过')).not.toBeInTheDocument();
    expect(screen.getByText('运行状态：运行正常')).toBeInTheDocument();
    expect(screen.queryByText('配置受升级保护限制')).not.toBeInTheDocument();
  });
  it('shows unknown runtime and missing evidence without inventing a version or upgrade', () => {
    render(
      <ServiceInfoHeader
        service={{
          ...service,
          serviceStateCode: 99,
          registeredProgramVersion: undefined,
          serviceUpgrade: null,
        }}
      />,
    );
    expect(screen.getByText('运行状态：状态未知')).toBeInTheDocument();
    expect(screen.getByText('版本未知')).toBeInTheDocument();
    expect(screen.queryByText('升级待验收')).not.toBeInTheDocument();
  });
  it.each([
    ['MIGRATING_SCHEMA', 'UPGRADE', '升级中', 'blue'],
    ['AWAITING_ACCEPTANCE', 'UPGRADE', '升级待验收', 'orange'],
    ['FAILED', 'UPGRADE', '异常需处理', 'error'],
    ['INDETERMINATE', 'UPGRADE', '异常需处理', 'error'],
    ['STOPPED_OPERATOR', 'UPGRADE', '异常需处理', 'error'],
    ['STOPPING_OPERATOR', 'UPGRADE', '异常需处理', 'error'],
    ['ROLLBACK_WAIT_BACKUP_RESTORE', 'UPGRADE', '回滚中', 'blue'],
    ['ROLLED_BACK', 'UPGRADE', '已回滚', 'default'],
    ['INSTALLING_TARGET', 'INSTALL', '安装中', 'blue'],
    ['SUCCEEDED', 'INSTALL', '安装完成', 'success'],
    ['NEW_PHASE', 'UPGRADE', '异常需处理', 'error'],
  ])('maps phase %s/%s independently of runtime health', (phase, operationKind, text, color) => {
    render(
      <ServiceUpgradePhaseTag
        phase={phase}
        operationKind={operationKind}
        compact
      />,
    );
    expect(screen.getByText(text)).toHaveClass(`ant-tag-${color}`);
  });
});
