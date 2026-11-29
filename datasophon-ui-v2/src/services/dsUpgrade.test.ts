import { request } from '@umijs/max';
import { beforeEach, expect, it, vi } from 'vitest';
import { confirmDsUpgradeAcceptance, getCurrentDsUpgrade } from './dsUpgrade';

vi.mock('@umijs/max', () => ({ request: vi.fn() }));
beforeEach(() => vi.clearAllMocks());
it('discovers upgrade using instance and cluster identities via GET', async () => {
  await getCurrentDsUpgrade(5, 17);
  expect(request).toHaveBeenCalledWith(
    '/cluster/5/ds-upgrade/instances/17/current',
    { method: 'GET', skipErrorHandler: true },
  );
});
it('requires an explicit POST confirmation and encodes the upgrade identity', async () => {
  await confirmDsUpgradeAcceptance(5, 'upgrade/17');
  expect(request).toHaveBeenCalledWith(
    '/cluster/5/ds-upgrade/upgrade%2F17/acceptance-confirmation',
    {
      method: 'POST',
      data: { confirmed: true },
      skipErrorHandler: true,
    },
  );
});
