import { request } from '@umijs/max';

export function getCurrentDsUpgrade(clusterId: number, instanceId: number) {
  return request<DATASOPHON.ApiResponse<DATASOPHON.DsUpgradeStatus | null>>(
    `/cluster/${clusterId}/ds-upgrade/instances/${instanceId}/current`,
    { method: 'GET', skipErrorHandler: true },
  );
}

export function confirmDsUpgradeAcceptance(
  clusterId: number,
  upgradeId: string,
) {
  return request<DATASOPHON.ApiResponse<DATASOPHON.DsUpgradeStatus>>(
    `/cluster/${clusterId}/ds-upgrade/${encodeURIComponent(upgradeId)}/acceptance-confirmation`,
    { method: 'POST', data: { confirmed: true }, skipErrorHandler: true },
  );
}
