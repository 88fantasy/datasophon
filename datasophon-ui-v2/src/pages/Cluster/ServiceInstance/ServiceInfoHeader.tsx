import { Alert, Badge, Space, Tag } from 'antd';
import DsUpgradePhaseTag, {
  isAcceptedUpgrade,
} from '@/components/DsUpgradePhaseTag';
import { serviceStatePresentation } from '@/utils/serviceState';
import { useUpgradeText } from '@/utils/upgradeText';

const stateLabels = {
  1: 'runtimeWaiting',
  2: 'runtimeHealthy',
  3: 'runtimeWarning',
  4: 'runtimeFailed',
} as const;

export default function ServiceInfoHeader({
  service,
}: {
  service: DATASOPHON.ServiceInstanceInfo;
}) {
  const t = useUpgradeText();
  const runtime = serviceStatePresentation(service.serviceStateCode);
  const summary = service.serviceUpgrade ?? service.dsUpgrade;
  const timeLabel =
    service.versionTimeType === 'UPGRADE'
      ? 'upgradeTime'
      : service.versionTimeType === 'INSTALL'
        ? 'installTime'
        : 'versionTime';
  return (
    <section aria-label={t('serviceInfo')} className="mb-4">
      <Space wrap>
        <strong>{service.label || service.serviceName}</strong>
        <Tag title={t('registeredVersion')}>
          {service.registeredProgramVersion
            ? `v${service.registeredProgramVersion}`
            : t('unknownVersion')}
        </Tag>
        <span>
          {t('labelValue', {
            label: t(timeLabel),
            value: service.versionTime ?? t('unknown'),
          })}
        </span>
        <Badge
          status={runtime.status}
          text={t('runtime', {
            state: t(
              stateLabels[
                service.serviceStateCode as keyof typeof stateLabels
              ] ?? 'runtimeUnknown',
            ),
          })}
        />
        {service.upgradeAvailable && service.latestAvailableVersion && (
          <Tag color="blue">
            {t('badge', { version: service.latestAvailableVersion })}
          </Tag>
        )}
        {summary && (
          <DsUpgradePhaseTag
            phase={summary.phase}
            operationKind={summary.operationKind}
          />
        )}
        {summary && !isAcceptedUpgrade(summary) && (
          <>
            <span>
              {t(
                summary.operationKind === 'INSTALL'
                  ? 'installVersionChange'
                  : 'upgradeVersionChange',
                {
                  source: summary.sourceProgramVersion ?? '—',
                  target: summary.targetProgramVersion ?? '—',
                },
              )}
            </span>
            {(service.serviceName === 'DS' ||
              summary.observedSchemaVersion) && (
              <span>
                {t('schema', {
                  version:
                    summary.observedSchemaVersion ?? t('unverifiedSchema'),
                })}
              </span>
            )}
            <span>
              {t('updated', { time: summary.updateTime ?? t('unknown') })}
            </span>
          </>
        )}
      </Space>
      {summary?.configRestricted && (
        <Alert
          className="mt-2"
          type="warning"
          showIcon
          title={t('configRestricted')}
          description={t(
            summary.phase === 'AWAITING_ACCEPTANCE'
              ? 'configAcceptance'
              : 'configActive',
          )}
        />
      )}
    </section>
  );
}
