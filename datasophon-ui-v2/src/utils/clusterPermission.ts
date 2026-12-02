export function isSystemAdmin(user?: DATASOPHON.CurrentUser) {
  return user?.access === 'admin' || (user?.userid ?? user?.id) === 1;
}

export function canManageCluster(
  user: DATASOPHON.CurrentUser | undefined,
  cluster: DATASOPHON.ClusterInfo | undefined,
) {
  const id = user?.userid ?? user?.id;
  return (
    isSystemAdmin(user) ||
    (id != null &&
      Boolean(
        cluster?.clusterManagerList?.some((manager) => manager.id === id),
      ))
  );
}
