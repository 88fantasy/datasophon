import {
  AlertOutlined,
  ClusterOutlined,
  DashboardOutlined,
  DesktopOutlined,
  FundProjectionScreenOutlined,
  HistoryOutlined,
  ImportOutlined,
  MenuFoldOutlined,
  MenuUnfoldOutlined,
  NodeIndexOutlined,
  PlusOutlined,
  ReloadOutlined,
  SettingOutlined,
  UploadOutlined,
} from '@ant-design/icons';
import { PageContainer } from '@ant-design/pro-components';
import {
  history,
  Outlet,
  useIntl,
  useLocation,
  useModel,
  useParams,
} from '@umijs/max';
import {
  Alert,
  App,
  Badge,
  Breadcrumb,
  Button,
  Dropdown,
  Layout,
  Menu,
  Spin,
  Tag,
} from 'antd';
import React, {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import DsUpgradePhaseTag, {
  isAcceptedUpgrade,
} from '@/components/DsUpgradePhaseTag';
import ClusterContext from '@/context/ClusterContext';
import { listClusters } from '@/services/cluster';
import { listAllK8sInstances } from '@/services/k8s';
import { listClusterServices } from '@/services/service';
import {
  refreshRepositoryVersions,
  upgradeError,
} from '@/services/serviceUpgrade';
import { isSystemAdmin } from '@/utils/clusterPermission';
import { serviceStatePresentation } from '@/utils/serviceState';
import { isUpgradePhase, useUpgradeText } from '@/utils/upgradeText';
import AddServiceModal from '../AddService/AddServiceModal';
import UploadManifestModal from '../Deploy/UploadManifestModal';
import UploadPackageModal from '../Deploy/UploadPackageModal';
import useStyles from './style';

const { Sider, Content } = Layout;

const CATALOG_LABEL: Record<string, string> = {
  ENVIRONMENT: '基础组件',
  MIDDLEWARE: '中间件',
  APPLICATION: '应用',
};

/** 侧边栏服务分组顺序，物理集群与 K8s 集群共用 */
const CATALOG_ORDER = ['ENVIRONMENT', 'MIDDLEWARE', 'APPLICATION'];

const STATE_BADGE_COLOR: Record<
  number,
  'success' | 'error' | 'warning' | 'default'
> = {
  1: 'default',
  2: 'success',
  3: 'warning',
  4: 'error',
};

/** K8s 实例状态：0 初始化 / 1 成功 / 2 失败 */
const K8S_STATE_BADGE_COLOR: Record<number, 'success' | 'error' | 'default'> = {
  0: 'default',
  1: 'success',
  2: 'error',
};

interface K8sInstanceMenuItemProps {
  instance: DATASOPHON.K8sServiceInstanceVO;
}

const K8sInstanceMenuItem: React.FC<K8sInstanceMenuItemProps> = ({
  instance,
}) => {
  const t = useUpgradeText();
  // 轻对账发现 release 已从集群消失时，状态色让位给失联提示
  const badgeStatus = instance.missing
    ? 'error'
    : (K8S_STATE_BADGE_COLOR[instance.state] ?? 'default');
  return (
    <div style={{ display: 'flex', alignItems: 'center', width: '100%' }}>
      <Badge status={badgeStatus} />
      <span
        style={{
          marginLeft: 8,
          overflow: 'hidden',
          textOverflow: 'ellipsis',
          whiteSpace: 'nowrap',
        }}
        title={instance.missing ? t('helmReleaseMissing') : undefined}
      >
        {instance.serviceName}
        {instance.missing ? t('helmReleaseMissingSuffix') : ''}
      </span>
    </div>
  );
};

interface ServiceMenuItemProps {
  service: DATASOPHON.ServiceInstanceInfo;
}

const ServiceMenuItem: React.FC<ServiceMenuItemProps> = ({ service }) => {
  const t = useUpgradeText();
  const badgeStatus = STATE_BADGE_COLOR[service.serviceStateCode] ?? 'default';
  const attempt = service.serviceUpgrade ?? service.dsUpgrade;
  const summary = !isAcceptedUpgrade(attempt) ? attempt : null;
  const runtime = serviceStatePresentation(service.serviceStateCode);
  const tooltip = t('sidebarTooltip', {
    name: service.label || service.serviceName,
    runtime: t('runtime', { state: t(runtime.textKey) }),
    alerts: t('alertCount', { count: service.alertNum ?? 0 }),
    restart: service.needRestart ? t('needsRestartSuffix') : '',
    upgrade: summary
      ? t('sidebarUpgradeSuffix', {
          phase: isUpgradePhase(summary.phase)
            ? t(summary.phase)
            : t('unknownPhase', { phase: summary.phase }),
          time: summary.updateTime ?? t('unknown'),
        })
      : '',
  });
  return (
    <div className="flex w-full items-center justify-between" title={tooltip}>
      <span className="min-w-0 flex-1 leading-5">
        <span className="block truncate">
          <Badge status={badgeStatus} />
          <span className="ms-2">{service.label || service.serviceName}</span>
        </span>
        {summary && (
          <span className="ms-3.5 block">
            <DsUpgradePhaseTag
              phase={summary.phase}
              operationKind={summary.operationKind}
              compact
            />
          </span>
        )}
        {service.upgradeAvailable && service.latestAvailableVersion && (
          <span className="ms-3.5 block truncate">
            <Tag color="blue">
              {t('badge', { version: service.latestAvailableVersion })}
            </Tag>
          </span>
        )}
      </span>
      <span
        className="ms-2 inline-flex shrink-0 items-center gap-1"
        onClick={(e) => e.stopPropagation()}
      >
        {service.alertNum > 0 && (
          <Tag className="m-0 px-1 text-xs" color="orange">
            {service.alertNum}
          </Tag>
        )}
        {service.needRestart && (
          <ReloadOutlined className="text-xs opacity-60" />
        )}
      </span>
    </div>
  );
};

const ClusterLayout: React.FC = () => {
  const { styles } = useStyles();
  const intl = useIntl();
  const t = useUpgradeText();
  const serviceRefreshFailed = t('serviceRefreshFailed');
  const { initialState } = useModel('@@initialState');
  const { message } = App.useApp();
  const [syncing, setSyncing] = useState(false);
  const syncingRef = useRef(false);
  const location = useLocation();
  const { clusterId } = useParams<{ clusterId: string }>();
  const numericClusterId = Number(clusterId);

  // ── 集群基本信息（挂载时一次性获取）────────────────────────
  const [clusterInfo, setClusterInfo] = useState<DATASOPHON.ClusterInfo | null>(
    null,
  );
  const [clusterLoading, setClusterLoading] = useState(true);
  const [clusterError, setClusterError] = useState(false);
  const [clusterRetry, setClusterRetry] = useState(0);
  const [collapsed, setCollapsed] = useState(false);

  // ── 部署/添加服务弹窗可见状态 ─────────────────────────────
  const [manifestModalOpen, setManifestModalOpen] = useState(false);
  const [packageModalOpen, setPackageModalOpen] = useState(false);
  const [addServiceModalOpen, setAddServiceModalOpen] = useState(false);

  useEffect(() => {
    let cancelled = false;
    setClusterLoading(true);
    setClusterError(false);
    setClusterInfo(null);
    listClusters()
      .then((res) => {
        if (cancelled) return;
        const list = Array.isArray(res) ? res : (res.data ?? []);
        setClusterInfo(list.find((c) => c.id === numericClusterId) ?? null);
      })
      .catch(() => {
        if (!cancelled) setClusterError(true);
      })
      .finally(() => {
        if (!cancelled) setClusterLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [numericClusterId, clusterRetry]);

  // ── K8s 集群没有集群看板页，落到 /overview 时兜底回主机管理 ────────
  useEffect(() => {
    if (
      clusterInfo?.archType === 'k8s' &&
      location.pathname === `/cluster/${numericClusterId}/overview`
    ) {
      history.replace(`/cluster/${numericClusterId}/host`);
    }
  }, [clusterInfo?.archType, location.pathname, numericClusterId]);

  // ── 服务状态：后台暂停轮询，慢请求完成前不重复发送 ───────────────
  const [serviceList, setServiceList] = useState<
    DATASOPHON.ServiceInstanceInfo[]
  >([]);
  const [k8sInstances, setK8sInstances] = useState<
    DATASOPHON.K8sServiceInstanceVO[]
  >([]);
  const [servicesError, setServicesError] = useState(false);
  const [lastUpdated, setLastUpdated] = useState<Date | null>(null);

  const serviceRefresh = useRef<{
    clusterId: number;
    run: () => Promise<void>;
  } | null>(null);
  const refreshServices = useCallback(async () => {
    if (serviceRefresh.current?.clusterId === numericClusterId) {
      await serviceRefresh.current.run();
    }
  }, [numericClusterId]);

  const syncRepository = async () => {
    if (syncingRef.current || !isSystemAdmin(initialState?.currentUser)) return;
    syncingRef.current = true;
    setSyncing(true);
    try {
      const result = await refreshRepositoryVersions();
      await refreshServices();
      if (!result.metaStorageAvailable || result.errors?.length) {
        message.warning(
          [t('syncPartial'), ...(result.errors ?? [])].join(' · '),
        );
      } else {
        message.success(t('synced'));
      }
    } catch (cause) {
      message.error(upgradeError(cause, t('syncFailed')));
    } finally {
      syncingRef.current = false;
      setSyncing(false);
    }
  };

  useEffect(() => {
    setServiceList([]);
    setK8sInstances([]);
    setServicesError(false);
    setLastUpdated(null);
    if (!clusterInfo || clusterInfo.id !== numericClusterId) return;

    let cancelled = false;
    let pending: Promise<void> | null = null;
    const refresh = (force = false): Promise<void> => {
      if (cancelled || (!force && document.hidden)) return Promise.resolve();
      // A forced read must start after an in-flight poll, which may predate acceptance.
      if (pending)
        return force
          ? pending.catch(() => {}).then(() => refresh(true))
          : pending;
      pending = (async () => {
        try {
          if (clusterInfo.archType === 'k8s') {
            const res = await listAllK8sInstances(numericClusterId);
            if (cancelled) return;
            setK8sInstances(Array.isArray(res) ? res : (res.data ?? []));
          } else {
            const res = await listClusterServices(numericClusterId);
            if (cancelled) return;
            if (!Array.isArray(res) && !res.success)
              throw new Error(serviceRefreshFailed);
            setServiceList(Array.isArray(res) ? res : (res.data ?? []));
          }
          setServicesError(false);
          setLastUpdated(new Date());
        } catch (error) {
          if (!cancelled) setServicesError(true);
          throw error;
        } finally {
          pending = null;
        }
      })();
      return pending;
    };
    // Errors remain visible above the child page; automatic polling can retry GET only.
    const poll = () => {
      void refresh().catch(() => {});
    };
    const manual = { clusterId: numericClusterId, run: () => refresh(true) };
    serviceRefresh.current = manual;
    poll();
    const timer = setInterval(poll, 3000);
    document.addEventListener('visibilitychange', poll);
    return () => {
      cancelled = true;
      if (serviceRefresh.current === manual) serviceRefresh.current = null;
      clearInterval(timer);
      document.removeEventListener('visibilitychange', poll);
    };
  }, [clusterInfo, numericClusterId, serviceRefreshFailed]);

  // ── 按 catalog 分组 ────────────────────────────────────
  const groupedServices = useMemo(() => {
    const groups: Record<string, DATASOPHON.ServiceInstanceInfo[]> = {};
    for (const svc of serviceList) {
      const cat = svc.catalog || 'OTHER';
      if (!groups[cat]) groups[cat] = [];
      groups[cat].push(svc);
    }
    return groups;
  }, [serviceList]);

  // ── 菜单项 ────────────────────────────────────────────
  const menuItems = useMemo(() => {
    const baseItem = {
      key: `/cluster/${numericClusterId}/host`,
      icon: <DesktopOutlined />,
      label: '主机管理',
    };

    // 仅物理集群有集群看板；K8s 集群的落地页/首位菜单仍是「监控概览」（K8sDashboard）。
    const overviewItem = {
      key: `/cluster/${numericClusterId}/overview`,
      icon: <DashboardOutlined />,
      label: intl.formatMessage({
        id: 'menu.cluster-overview',
        defaultMessage: '集群看板',
      }),
    };

    const bottomItems = [
      { type: 'divider' as const },
      {
        key: 'service-manage',
        icon: <ClusterOutlined />,
        label: '服务管理',
        disabled: true,
      },
      {
        key: `/cluster/${numericClusterId}/alarm`,
        icon: <AlertOutlined />,
        label: '告警管理',
      },
      {
        key: `/cluster/${numericClusterId}/command`,
        icon: <HistoryOutlined />,
        label: '命令历史',
      },
      {
        key: `/cluster/${numericClusterId}/observability-collector`,
        icon: <FundProjectionScreenOutlined />,
        label: intl.formatMessage({
          id: 'menu.observability-collector',
          defaultMessage: '链路跟踪',
        }),
      },
      {
        key: `/cluster/${numericClusterId}/lineage`,
        icon: <NodeIndexOutlined />,
        label: intl.formatMessage({
          id: 'menu.lineage',
          defaultMessage: '数据血缘',
        }),
      },
      {
        key: 'system-center',
        icon: <SettingOutlined />,
        label: '系统中心',
        disabled: true,
      },
    ];

    if (clusterInfo?.archType === 'k8s') {
      // K8s：与物理集群一致按服务分类（catalog）分组，namespace 降为实例属性
      // catalog 落到未知值（含 null——如对应 frame 行被清理导致 LEFT JOIN 落空）的
      // 实例兜底进「其他」分组，保证「所有实例都会被渲染」这一不变量（D2）；
      // 否则这些实例在侧边栏彻底隐身，而「取消接管」按钮只在实例详情页里，
      // 导致登记记录无法从 UI 清理。
      const catalogGroups = [
        ...CATALOG_ORDER.map((catalog) => ({
          key: `cat-${catalog}`,
          label: CATALOG_LABEL[catalog] || catalog,
          instances: k8sInstances.filter((inst) => inst.catalog === catalog),
        })),
        {
          key: 'cat-OTHER',
          label: '其他',
          instances: k8sInstances.filter(
            (inst) => !CATALOG_ORDER.includes(inst.catalog),
          ),
        },
      ];
      const catItems = catalogGroups.flatMap(({ key, label, instances }) =>
        instances.length
          ? [
              {
                key,
                label,
                children: instances.map((inst) => ({
                  key: `/cluster/${numericClusterId}/service/${inst.id}`,
                  label: <K8sInstanceMenuItem instance={inst} />,
                })),
              },
            ]
          : [],
      );
      // 接管集群多一个「接管服务」入口，兼作 D13 的「重新扫描」入口
      const takeoverItem =
        clusterInfo?.manageMode === 'IMPORTED'
          ? [
              {
                key: `/cluster/${numericClusterId}/takeover`,
                icon: <ImportOutlined />,
                label: '接管服务',
              },
            ]
          : [];
      return [
        baseItem,
        {
          key: `/cluster/${numericClusterId}/k8s-dashboard`,
          icon: <FundProjectionScreenOutlined />,
          label: '监控概览',
        },
        ...takeoverItem,
        ...catItems,
        ...bottomItems,
      ];
    }

    // 物理集群：按 catalog 分组（原有逻辑不变）
    const items: any[] = [overviewItem, baseItem];
    for (const cat of CATALOG_ORDER) {
      const services = groupedServices[cat];
      if (!services?.length) continue;
      items.push({
        key: `cat-${cat}`,
        label: CATALOG_LABEL[cat] || cat,
        children: services.map((s) => ({
          key: `/cluster/${numericClusterId}/service/${s.id}`,
          label: <ServiceMenuItem service={s} />,
          className:
            s.upgradeAvailable ||
            ((s.serviceUpgrade ?? s.dsUpgrade) &&
              !isAcceptedUpgrade(s.serviceUpgrade ?? s.dsUpgrade))
              ? '!h-auto !min-h-[60px] !py-1 !leading-5'
              : undefined,
        })),
      });
    }
    return [...items, ...bottomItems];
  }, [
    clusterInfo?.archType,
    clusterInfo?.manageMode,
    groupedServices,
    k8sInstances,
    numericClusterId,
    intl,
  ]);

  // ── 渲染 ──────────────────────────────────────────────
  if (clusterLoading || (clusterInfo && clusterInfo.id !== numericClusterId)) {
    return (
      <div
        style={{
          display: 'flex',
          justifyContent: 'center',
          padding: 120,
        }}
      >
        <Spin size="large" />
      </div>
    );
  }

  if (clusterError) {
    return (
      <PageContainer title={t('clusterLoadFailed')}>
        <Alert
          type="error"
          showIcon
          title={t('clusterLoadFailedDetail')}
          action={
            <Button onClick={() => setClusterRetry((value) => value + 1)}>
              {t('retry')}
            </Button>
          }
        />
      </PageContainer>
    );
  }

  if (!clusterInfo) {
    return (
      <PageContainer title="集群不存在">
        <p>未找到集群（ID: {clusterId}），请返回集群列表重新选择。</p>
      </PageContainer>
    );
  }

  const currentPath = location.pathname.replace(/^\/ddh(?=\/|$)/, '');
  const selectedPath =
    currentPath.match(/^\/cluster\/[^/]+\/service\/[^/]+/)?.[0] ??
    currentPath.match(/^\/cluster\/[^/]+\/[^/]+/)?.[0] ??
    currentPath;
  const selectedService = [...serviceList, ...k8sInstances].find(
    (service) =>
      `/cluster/${numericClusterId}/service/${service.id}` === selectedPath,
  );
  const selectedMenu = menuItems.find((item) => item.key === selectedPath);
  const pageTitle = selectedService
    ? ('label' in selectedService && selectedService.label) ||
      selectedService.serviceName
    : selectedMenu?.label || '服务详情';
  const clusterHome = `/cluster/${numericClusterId}/${clusterInfo.archType === 'k8s' ? 'host' : 'overview'}`;

  return (
    <ClusterContext.Provider
      value={{
        clusterId: numericClusterId,
        clusterInfo,
        serviceList,
        refreshServices,
      }}
    >
      {clusterInfo.archType !== 'k8s' && (
        <>
          <UploadManifestModal
            open={manifestModalOpen}
            onClose={() => setManifestModalOpen(false)}
          />
          <UploadPackageModal
            open={packageModalOpen}
            onClose={() => setPackageModalOpen(false)}
          />
          <AddServiceModal
            open={addServiceModalOpen}
            onClose={() => setAddServiceModalOpen(false)}
          />
        </>
      )}
      <PageContainer
        pageHeaderRender={false}
        childrenContentStyle={{ padding: 0 }}
      >
        <Layout className={styles.pageLayout}>
          <Sider
            width={216}
            theme="dark"
            className={styles.sider}
            breakpoint="lg"
            collapsedWidth={0}
            collapsed={collapsed}
            onBreakpoint={setCollapsed}
            trigger={null}
          >
            <div className={styles.siderBody}>
              <div className={styles.siderHeader}>
                <span className={styles.siderEyebrow}>集群</span>
                <span className={styles.siderClusterName}>
                  {clusterInfo.clusterName}
                </span>
              </div>
              <Menu
                theme="dark"
                mode="inline"
                className={styles.menu}
                selectedKeys={[selectedPath]}
                items={menuItems}
                onClick={({ key }) => {
                  if (!key.startsWith('/')) return;
                  history.push(key);
                }}
              />
            </div>
          </Sider>
          <Content className={styles.content}>
            <div className={styles.contentInner}>
              <div className={styles.clusterBar}>
                <div className={styles.clusterIdentity}>
                  <Breadcrumb
                    className={styles.breadcrumb}
                    items={[
                      {
                        title: (
                          <Button
                            type="link"
                            size="small"
                            onClick={() => history.push('/colony')}
                          >
                            集群管理
                          </Button>
                        ),
                      },
                      {
                        title: (
                          <Button
                            type="link"
                            size="small"
                            onClick={() => history.push(clusterHome)}
                          >
                            {clusterInfo.clusterName}
                          </Button>
                        ),
                      },
                      {
                        title:
                          selectedPath !== currentPath ? (
                            <Button
                              type="link"
                              size="small"
                              onClick={() => history.push(selectedPath)}
                            >
                              {pageTitle}
                            </Button>
                          ) : (
                            pageTitle
                          ),
                      },
                      ...(selectedPath !== currentPath
                        ? [
                            {
                              title: currentPath.includes('/ds-workflow/')
                                ? '工作流实例'
                                : '详情',
                            },
                          ]
                        : []),
                    ]}
                  />
                  <div className={styles.clusterNameRow}>
                    <Button
                      type="text"
                      aria-label={collapsed ? '展开集群导航' : '收起集群导航'}
                      aria-expanded={!collapsed}
                      icon={
                        collapsed ? (
                          <MenuUnfoldOutlined />
                        ) : (
                          <MenuFoldOutlined />
                        )
                      }
                      onClick={() => setCollapsed((value) => !value)}
                    />
                    <span className={styles.clusterName}>
                      {clusterInfo.clusterName}
                    </span>
                    <Tag
                      color={
                        STATE_BADGE_COLOR[clusterInfo.clusterStateCode ?? 0] ??
                        'default'
                      }
                      variant="filled"
                    >
                      {clusterInfo.clusterState ?? '状态未知'}
                    </Tag>
                  </div>
                </div>
                {clusterInfo.archType !== 'k8s' && (
                  <div className={styles.clusterActions}>
                    {isSystemAdmin(initialState?.currentUser) && (
                      <Button
                        icon={<ReloadOutlined />}
                        loading={syncing}
                        onClick={() => void syncRepository()}
                      >
                        {t('sync')}
                      </Button>
                    )}
                    <Dropdown
                      menu={{
                        items: [
                          {
                            key: 'manifest',
                            label: '部署清单',
                            onClick: () => setManifestModalOpen(true),
                          },
                          {
                            key: 'package',
                            label: '部署包',
                            onClick: () => setPackageModalOpen(true),
                          },
                        ],
                      }}
                    >
                      <Button icon={<UploadOutlined />}>上传部署</Button>
                    </Dropdown>
                    <Button
                      type="primary"
                      icon={<PlusOutlined />}
                      onClick={() => setAddServiceModalOpen(true)}
                    >
                      添加服务
                    </Button>
                  </div>
                )}
              </div>
              {servicesError && (
                <Alert
                  type="warning"
                  showIcon
                  title={t('serviceRefreshFailed')}
                  description={
                    lastUpdated
                      ? t('serviceRefreshStale', {
                          time: lastUpdated.toLocaleTimeString(),
                        })
                      : t('serviceRefreshEmpty')
                  }
                  style={{ marginBottom: 16 }}
                />
              )}
              <div className={styles.outlet}>
                <Outlet />
              </div>
            </div>
          </Content>
        </Layout>
      </PageContainer>
    </ClusterContext.Provider>
  );
};

export default ClusterLayout;
