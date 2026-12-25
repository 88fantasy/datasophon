import { useIntl } from '@umijs/max';
import messages from '@/locales/zh-CN/serviceUpgrade';

type Key = keyof typeof messages extends `upgrade.${infer Name}` ? Name : never;

export const UPGRADE_PHASES = [
  'PREPARED',
  'STOPPING_OLD_ROLES',
  'MIGRATING_SCHEMA',
  'SCHEMA_MIGRATED',
  'PREPARING_NODES',
  'INSTALLING_TARGET',
  'CONFIGURING_TARGET',
  'INITIALIZING_SCHEMA',
  'VERIFYING_SCHEMA',
  'STARTING_TARGET',
  'AWAITING_ACCEPTANCE',
  'STOPPING_OPERATOR',
  'STOPPED_OPERATOR',
  'SUCCEEDED',
  'CANCELLED',
  'FAILED',
  'INDETERMINATE',
  'ROLLBACK_STOPPING_TARGET',
  'ROLLBACK_WAIT_BACKUP_RESTORE',
  'ROLLBACK_RESTORING_NODES',
  'ROLLBACK_STARTING_OLD',
  'ROLLED_BACK',
] as const;

export type UpgradePhase = (typeof UPGRADE_PHASES)[number];

const UPGRADE_PHASE_SET: ReadonlySet<string> = new Set(UPGRADE_PHASES);

export function useUpgradeText() {
  const intl = useIntl();
  return (key: Key, values?: Record<string, string | number>) => {
    const id = `upgrade.${key}` as const;
    return intl.formatMessage({ id, defaultMessage: messages[id] }, values);
  };
}

export function isUpgradePhase(phase: string): phase is UpgradePhase {
  return UPGRADE_PHASE_SET.has(phase);
}

type Translate = ReturnType<typeof useUpgradeText>;

export const isTerminalPhase = (phase: string) =>
  ['SUCCEEDED', 'ROLLED_BACK', 'CANCELLED'].includes(phase);

export const isFailedPhase = (phase: string) =>
  phase === 'FAILED' || phase === 'INDETERMINATE';

export function upgradePhaseText(
  t: Translate,
  phase: string,
  unknown: 'raw' | 'label' = 'label',
) {
  if (isUpgradePhase(phase)) return t(phase);
  return unknown === 'raw' ? phase : t('unknownPhase', { phase });
}

export function upgradeModeText(t: Translate, mode: string) {
  if (mode === 'STATEFUL_FULL_STOP') return t('stateful');
  if (mode === 'STATELESS_DIRECT') return t('stateless');
  if (mode === 'ROLLING_STATEFUL') return t('rolling');
  return mode;
}

export function versionChange(
  t: Translate,
  status: Pick<
    DATASOPHON.ServiceUpgradeSummary,
    'sourceProgramVersion' | 'targetProgramVersion'
  >,
  key:
    | 'versionChange'
    | 'installVersionChange'
    | 'upgradeVersionChange' = 'versionChange',
) {
  return t(key, {
    source: status.sourceProgramVersion ?? '—',
    target: status.targetProgramVersion ?? '—',
  });
}
