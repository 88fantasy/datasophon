import { describe, expect, it } from 'vitest';
import { canManageCluster, isSystemAdmin } from './clusterPermission';

const cluster = {
  id: 5,
  clusterManagerList: [{ id: 7, username: 'manager' }],
} as DATASOPHON.ClusterInfo;

describe('clusterPermission', () => {
  it('treats userid 1 and legacy id 1 as the only system administrator', () => {
    expect(isSystemAdmin({ userid: 1, access: 'user' })).toBe(true);
    expect(isSystemAdmin({ id: 1, access: 'user' })).toBe(true);
    expect(canManageCluster({ userid: 1, access: 'user' }, cluster)).toBe(true);
  });

  it('lets a cluster manager operate that cluster without becoming a system administrator', () => {
    const user = { userid: 7, access: 'user' } as DATASOPHON.CurrentUser;
    expect(isSystemAdmin(user)).toBe(false);
    expect(canManageCluster(user, cluster)).toBe(true);
  });

  it('does not treat access admin as a system administrator unless the id is 1', () => {
    const user = { userid: 3, access: 'admin' } as DATASOPHON.CurrentUser;
    expect(isSystemAdmin(user)).toBe(false);
    expect(canManageCluster(user, cluster)).toBe(false);
  });

  it('rejects an ordinary user', () => {
    const user = { userid: 9, access: 'user' } as DATASOPHON.CurrentUser;
    expect(isSystemAdmin(user)).toBe(false);
    expect(canManageCluster(user, cluster)).toBe(false);
  });
});
