import { Tag } from 'antd';

import {
  isFailedPhase,
  isTerminalPhase,
  isUpgradePhase,
  upgradePhaseText,
  useUpgradeText,
} from '@/utils/upgradeText';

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
  const problem =
    isFailedPhase(phase) ||
    ['STOPPING_OPERATOR', 'STOPPED_OPERATOR'].includes(phase) ||
    !isUpgradePhase(phase);
  const terminal = isTerminalPhase(phase);
  const accepting = phase === 'AWAITING_ACCEPTANCE';
  const text =
    install && phase === 'SUCCEEDED'
      ? t('installSucceeded')
      : install && phase === 'FAILED'
        ? t('installFailed')
        : install && phase === 'INDETERMINATE'
          ? t('installUnknown')
          : upgradePhaseText(t, phase);
  const color = problem
    ? 'error'
    : accepting
      ? 'orange'
      : phase === 'SUCCEEDED'
        ? 'success'
        : terminal
          ? 'default'
          : 'blue';
  let label = text;
  if (compact && problem) label = t('problem');
  else if (compact && !terminal && !accepting)
    label = t(
      phase.startsWith('ROLLBACK_')
        ? 'rollingBack'
        : install
          ? 'installing'
          : 'upgrading',
    );
  return (
    <Tag color={color} title={text} className="me-0">
      {label}
    </Tag>
  );
}
