import { request } from '@umijs/max';

export interface UpgradeCandidate {
  frameServiceId: number;
  version: string;
  upgradeMode: 'STATELESS_DIRECT' | 'STATEFUL_FULL_STOP';
  requiresBackup: boolean;
  requiresAcceptance: boolean;
  compatible: boolean;
  incompatibleReason?: string;
}

interface Candidates {
  currentVersion: string;
  candidates: UpgradeCandidate[];
}

interface ConfigDiff {
  name: string;
  label?: string;
  currentValue?: unknown;
  targetDefaultValue?: unknown;
  mergedValue?: unknown;
  customized: boolean;
}

export interface ConfigPreview {
  preserved: ConfigDiff[];
  added: ConfigDiff[];
  removed: ConfigDiff[];
  changedDefaults: ConfigDiff[];
  mergedParameters: DATASOPHON.ConfigField[];
}

export interface UpgradeStatus extends DATASOPHON.DsUpgradeSummary {
  upgradeId: string;
  clusterId: number;
  serviceInstanceId: number;
  upgradeMode: UpgradeCandidate['upgradeMode'];
  commandId?: string;
  operatorStopCommandId?: string;
  backupReference?: string;
  schemaFingerprint?: string;
  lastError?: string;
  nodeProgress?: { hostname: string; roleName?: string; operation: string; result: string }[];
  pendingConfirmations?: string[];
}

export interface UpgradeExecution {
  upgradeId: string;
  serviceInstanceId: number;
  commandId: string;
  dagId: string;
}

export interface ReconcileResult {
  reconciled: boolean;
  commandId: string;
  attempt: UpgradeStatus;
  checks: { operation: string; hostname?: string; verified: boolean; result: string }[];
}

export type UpgradeAction = 'cancel' | 'close-failed-install' | 'acceptance-confirmation'
  | 'rollback/stop-confirmation' | 'rollback/restore-confirmation' | 'rollback/execute';

async function call<T>(path: string, method: 'GET' | 'POST', data?: object): Promise<T> {
  const result = await request<DATASOPHON.ApiResponse<T> & { msg?: string }>(path, {
    method,
    ...(data ? { data } : {}),
    skipErrorHandler: true,
  });
  if (result.success !== true) throw new Error(result.errorMessage || result.msg);
  return result.data;
}

export const serviceUpgradeApi = (clusterId: number) => {
  const base = `/cluster/${clusterId}/service-upgrades`;
  const attempt = (id: string) => `${base}/${encodeURIComponent(id)}`;
  return {
    candidates: (id: number) => call<Candidates>(`${base}/instances/${id}/candidates`, 'GET'),
    preview: (id: number, targetFrameServiceId: number) =>
      call<ConfigPreview>(`${base}/instances/${id}/config-preview`, 'POST', { targetFrameServiceId }),
    prepare: (data: {
      serviceInstanceId: number;
      targetFrameServiceId: number;
      schedulingDrained: boolean;
      backupReference?: string;
      backupRecoverabilityConfirmed?: boolean;
      configOverrides: Record<string, unknown>;
    }) => call<UpgradeStatus>(`${base}/prepare`, 'POST', data),
    execute: (id: string) => call<UpgradeExecution>(`${attempt(id)}/execute`, 'POST'),
    current: (id: number) => call<UpgradeStatus | null>(`${base}/instances/${id}/current`, 'GET'),
    action: (id: string, action: UpgradeAction, backupReference?: string) =>
      call<UpgradeStatus>(`${attempt(id)}/${action}`, 'POST',
        action === 'cancel' ? undefined : { confirmed: true, ...(backupReference ? { backupReference } : {}) }),
    reconcile: (id: string, commandId: string) => call<ReconcileResult>(
      `${attempt(id)}/reconcile-interrupted`, 'POST', { confirmed: true, commandId }),
  };
};

export const refreshRepositoryVersions = () =>
  call<{ metaStorageAvailable: boolean; errors: string[] }>('/frame/meta/refresh', 'POST');

export const upgradeError = (error: unknown, fallback: string) =>
  error instanceof Error && error.message ? error.message : fallback;
