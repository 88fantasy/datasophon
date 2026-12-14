import { Tag } from 'antd';

import { isUpgradePhase, useUpgradeText } from '@/utils/upgradeText';

interface Props {
  phase: string;
  operationKind: string;
  compact?: boolean;
}

export const isAcceptedUpgrade = (
  status: Pick<Props, 'phase' | 'operationKind'> | null | undefined,
) => status?.operationKind === 'UPGRADE' && status.phase === 'SUCCEEDED';

export default function ServiceUpgradePhaseTag({
  phase,
  operationKind,
  compact,
}: Props) {
  const t = useUpgradeText();
  if (isAcceptedUpgrade({ phase, operationKind })) return null;
  const install = operationKind === 'INSTALL';
  const problem = [
    'FAILED',
    'INDETERMINATE',
    'STOPPING_OPERATOR',
    'STOPPED_OPERATOR',
  ].includes(phase);
  const known = isUpgradePhase(phase);
  const text =
    install && phase === 'SUCCEEDED'
      ? t('installSucceeded')
      : install && phase === 'FAILED'
        ? t('installFailed')
        : install && phase === 'INDETERMINATE'
          ? t('installUnknown')
          : known
            ? t(phase)
            : t('unknownPhase', { phase });
  const color =
    problem || !known
      ? 'error'
      : phase === 'AWAITING_ACCEPTANCE'
        ? 'orange'
        : phase === 'SUCCEEDED'
          ? 'success'
          : ['ROLLED_BACK', 'CANCELLED'].includes(phase)
            ? 'default'
            : 'blue';
  const label = !compact
    ? text
    : problem || !known
      ? t('problem')
      : phase === 'AWAITING_ACCEPTANCE'
        ? t('AWAITING_ACCEPTANCE')
        : phase === 'SUCCEEDED' || ['ROLLED_BACK', 'CANCELLED'].includes(phase)
          ? text
          : phase.startsWith('ROLLBACK_')
            ? t('rollingBack')
            : install
              ? t('installing')
              : t('upgrading');
  return (
    <Tag color={color} title={text} className="me-0">
      {label}
    </Tag>
  );
}
