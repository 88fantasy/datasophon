import { request } from '@umijs/max';

export const UPGRADE_MODES = [
  'STATELESS_DIRECT',
  'STATEFUL_FULL_STOP',
  'ROLLING_STATEFUL',
] as const;

export type UpgradeMode = (typeof UPGRADE_MODES)[number];

export interface UpgradeCandidate {
  frameServiceId: number;
  version: string;
  upgradeMode: UpgradeMode | (string & {});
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
  sensitive?: boolean;
}

export interface ConfigPreview {
  preserved: ConfigDiff[];
  added: ConfigDiff[];
  removed: ConfigDiff[];
  changedDefaults: ConfigDiff[];
  mergedParameters: DATASOPHON.ConfigField[];
}

export interface UpgradeStatus extends Omit<
  DATASOPHON.ServiceUpgradeSummary,
  'configRestricted'
> {
  configRestricted?: boolean;
  upgradeId: string;
  clusterId: number;
  serviceInstanceId: number;
  upgradeMode: UpgradeCandidate['upgradeMode'];
  commandId?: string;
  operatorStopCommandId?: string;
  recoveryCommandId?: string;
  backupReference?: string;
  schemaFingerprint?: string;
  lastError?: string;
  nodeProgress?: { hostname: string; roleName?: string; operation: string; result: string }[];
  pendingConfirmations?: string[];
}

export interface UpgradeExecution {
  upgradeId: string;
  serviceInstanceId: number;
  upgradeMode: UpgradeCandidate['upgradeMode'];
  phase: string;
  commandId: string;
  dagId: string;
}

export interface UpgradeActionOptions {
  backupReference?: string;
  cleanupConfirmed?: boolean;
  cleanupReason?: string;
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
    action: (id: string, action: UpgradeAction, extra?: string | UpgradeActionOptions) => {
      const options: UpgradeActionOptions | undefined =
        typeof extra === 'string' ? { backupReference: extra } : extra;
      return call<UpgradeStatus>(
        `${attempt(id)}/${action}`,
        'POST',
        action === 'cancel'
          ? undefined
          : {
              confirmed: true,
              ...(options?.backupReference
                ? { backupReference: options.backupReference }
                : {}),
              ...(action === 'close-failed-install'
                ? {
                    cleanupConfirmed: options?.cleanupConfirmed === true,
                    cleanupReason: options?.cleanupReason ?? '',
                  }
                : {}),
            },
      );
    },
    reconcile: (id: string, commandId: string) => call<ReconcileResult>(
      `${attempt(id)}/reconcile-interrupted`, 'POST', { confirmed: true, commandId }),
  };
};

export const refreshRepositoryVersions = () =>
  call<{ metaStorageAvailable: boolean; errors: string[] }>('/frame/meta/refresh', 'POST');

function nonSuccessBody(error: unknown):
  | { errorMessage?: unknown; msg?: unknown }
  | undefined {
  if (typeof error !== 'object' || error === null || !('response' in error))
    return undefined;
  const response = (error as { response?: { status?: unknown; data?: unknown } })
    .response;
  if (!response || typeof response.status !== 'number') return undefined;
  if (response.status >= 200 && response.status < 300) return undefined;
  if (typeof response.data !== 'object' || response.data === null) return {};
  return response.data as { errorMessage?: unknown; msg?: unknown };
}

function responseText(value: unknown) {
  return typeof value === 'string' ? value.trim() : '';
}

export const upgradeError = (error: unknown, fallback: string) => {
  const body = nonSuccessBody(error);
  if (body)
    return responseText(body.errorMessage) || responseText(body.msg) || fallback;
  return error instanceof Error && error.message ? error.message : fallback;
};
