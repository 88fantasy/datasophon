import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { history } from '@umijs/max';
import {
  Children,
  type CSSProperties,
  type ReactNode,
  useContext,
} from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import ClusterContext from '@/context/ClusterContext';
import { listClusters } from '@/services/cluster';
import { listAllK8sInstances } from '@/services/k8s';
import { listClusterServices } from '@/services/service';
import { refreshRepositoryVersions } from '@/services/serviceUpgrade';
import ClusterLayout from './index';

const { auth, feedback } = vi.hoisted(() => ({
  auth: { user: undefined as DATASOPHON.CurrentUser | undefined },
  feedback: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
}));

vi.mock('@umijs/max', () => ({
  history: {
    location: { pathname: '/cluster/7/host' },
    push: vi.fn(),
    replace: vi.fn(),
  },
  Outlet: () => {
    const ctx = useContext(ClusterContext);
    return (
      <div>
        cluster page
        <button
          type="button"
          onClick={() => {
            void ctx?.refreshServices?.().catch(() => {});
          }}
        >
          强制刷新服务
        </button>
        <span data-testid="shared-services">
          {ctx?.serviceList?.map((service) => service.id).join(',') ??
            'unavailable'}
        </span>
      </div>
    );
  },
  useIntl: () => ({
    formatMessage: (
      { defaultMessage }: { defaultMessage: string },
      values?: Record<string, string | number>,
    ) =>
      defaultMessage.replace(/\{(\w+)\}/g, (_, key) =>
        String(values?.[key] ?? ''),
      ),
  }),
  useModel: () => ({ initialState: { currentUser: auth.user } }),
  useLocation: () => history.location,
  useParams: () => ({ clusterId: history.location.pathname.split('/')[2] }),
}));

vi.mock('@ant-design/pro-components', () => ({
  PageContainer: ({
    children,
    childrenContentStyle,
    pageHeaderRender,
  }: {
    children: ReactNode;
    childrenContentStyle?: CSSProperties;
    pageHeaderRender?: false;
  }) => (
    <div
      data-testid="cluster-page-shell"
      data-page-header-render={String(pageHeaderRender)}
      style={childrenContentStyle}
    >
      {children}
    </div>
  ),
}));

vi.mock('antd', async () => {
  const Layout = ({ children }: { children: ReactNode }) => (
    <div>{children}</div>
  );
  Layout.Sider = ({
    children,
    className,
    collapsed,
    breakpoint,
  }: {
    children: ReactNode;
    className?: string;
    collapsed?: boolean;
    breakpoint?: string;
  }) => (
    <aside
      className={className}
      data-testid="cluster-sider"
      data-collapsed={String(collapsed)}
      data-breakpoint={breakpoint}
    >
      {children}
    </aside>
  );
  Layout.Content = ({
    children,
    className,
  }: {
    children: ReactNode;
    className?: string;
  }) => (
    <main data-testid="cluster-content" className={className}>
      {children}
    </main>
  );

  return {
    App: { useApp: () => ({ message: feedback }) },
    Alert: ({
      title,
      description,
      action,
    }: {
      title: ReactNode;
      description?: ReactNode;
      action?: ReactNode;
    }) => (
      <div role="alert">
        {title}
        {description}
        {action}
      </div>
    ),
    Breadcrumb: ({ items }: { items: Array<{ title: ReactNode }> }) => (
      <div>{Children.toArray(items.map((item) => item.title))}</div>
    ),
    Badge: ({ status }: { status?: string }) => (
      <i data-testid="badge" data-status={status} />
    ),
    Button: ({
      children,
      onClick,
      ...props
    }: {
      children: ReactNode;
      onClick?: () => void;
      [key: string]: unknown;
    }) => (
      <button
        type="button"
        onClick={onClick}
        aria-label={props['aria-label'] as string}
      >
        {children}
      </button>
    ),
    Dropdown: ({ children }: { children: ReactNode }) => <>{children}</>,
    Layout,
    Menu: ({
      items,
      selectedKeys,
    }: {
      selectedKeys: string[];
      items: Array<{
        key?: string;
        children?: Array<{
          key?: string;
          label?: ReactNode;
          className?: string;
          style?: CSSProperties;
        }>;
      }>;
    }) => (
      <nav data-testid="cluster-menu" data-selected={selectedKeys.join()}>
        {items.map((item, index) => (
          // key 与 children 分开渲染：菜单项的 textContent 必须只含 key，
          // 否则按 key 断言分组的用例会被子项文本污染
          <div key={item.key ?? `divider-${index}`}>
            <div data-testid="menu-item">{item.key ?? ''}</div>
            {item.children?.map((child) => (
              <div
                key={child.key}
                data-testid="menu-child-label"
                className={child.className}
                style={child.style}
              >
                {child.label}
              </div>
            ))}
          </div>
        ))}
      </nav>
    ),
    Spin: () => <div>loading</div>,
    Tag: ({
      children,
      color,
      title,
    }: {
      children: ReactNode;
      color?: string;
      title?: string;
    }) => (
      <span data-color={color} title={title}>
        {children}
      </span>
    ),
  };
});

vi.mock('@/services/serviceUpgrade', async (original) => ({
  ...(await original<typeof import('@/services/serviceUpgrade')>()),
  refreshRepositoryVersions: vi.fn(),
}));
vi.mock('@/services/cluster', () => ({ listClusters: vi.fn() }));
vi.mock('@/services/k8s', () => ({
  listAllK8sInstances: vi.fn(),
}));
vi.mock('@/services/service', () => ({ listClusterServices: vi.fn() }));
vi.mock('../AddService/AddServiceModal', () => ({ default: () => null }));
vi.mock('../Deploy/UploadManifestModal', () => ({ default: () => null }));
vi.mock('../Deploy/UploadPackageModal', () => ({ default: () => null }));
vi.mock('./style', () => ({
  default: () => ({
    styles: new Proxy(
      {},
      {
        get: (_target, property) => `style-${String(property)}`,
      },
    ),
  }),
}));

describe('ClusterLayout', () => {
  beforeEach(() => {
    vi.mocked(listClusters).mockResolvedValue({
      success: true,
      data: [{ id: 7, clusterName: 'test', archType: 'physical' }],
    } as never);
    vi.mocked(listClusterServices).mockResolvedValue({
      success: true,
      data: [],
    } as never);
  });

  it('lets the system administrator sync repository metadata and reloads the list', async () => {
    auth.user = {
      userid: 1,
      name: 'admin',
      email: 'admin@example.test',
      access: 'admin',
    };
    try {
      vi.mocked(refreshRepositoryVersions).mockResolvedValue({
        metaStorageAvailable: true,
        errors: [],
      });
      render(<ClusterLayout />);
      await screen.findByText('cluster page');
      await waitFor(() => expect(listClusterServices).toHaveBeenCalled());
      const reads = vi.mocked(listClusterServices).mock.calls.length;
      fireEvent.click(screen.getByText('同步仓库版本'));
      await waitFor(() =>
        expect(feedback.success).toHaveBeenCalledWith('仓库版本已同步'),
      );
      expect(refreshRepositoryVersions).toHaveBeenCalledTimes(1);
      expect(listClusterServices).toHaveBeenCalledTimes(reads + 1);
    } finally {
      auth.user = undefined;
    }
  });

  it('keeps the cluster sidebar flush with the shared content area on every child route', async () => {
    render(<ClusterLayout />);

    const shell = await screen.findByTestId('cluster-page-shell');
    expect(shell).toHaveAttribute('data-page-header-render', 'false');
    expect(shell).toHaveStyle({ padding: '0' });
    expect(screen.getByTestId('cluster-content')).toHaveClass('style-content');
    expect(screen.getByTestId('cluster-sider')).toHaveClass('style-sider');
    expect(screen.getByText('cluster page').parentElement).toHaveClass(
      'style-outlet',
    );
    expect(screen.getByText('上传部署')).toBeInTheDocument();
    expect(screen.getByText('添加服务')).toBeInTheDocument();
    expect(screen.getByText('cluster page')).toBeInTheDocument();
  });

  it('puts the cluster overview dashboard first in the menu for physical clusters, ahead of host management', async () => {
    render(<ClusterLayout />);

    const menuItemKeys = (await screen.findAllByTestId('menu-item')).map(
      (el) => el.textContent,
    );
    expect(menuItemKeys[0]).toBe('/cluster/7/overview');
    expect(menuItemKeys[1]).toBe('/cluster/7/host');
  });

  it('does not show the cluster overview dashboard for K8s clusters', async () => {
    vi.mocked(listClusters).mockResolvedValue({
      success: true,
      data: [{ id: 7, clusterName: 'test', archType: 'k8s' }],
    } as never);
    vi.mocked(listAllK8sInstances).mockResolvedValue({
      success: true,
      data: [],
    } as never);

    render(<ClusterLayout />);

    const menuItemKeys = (await screen.findAllByTestId('menu-item')).map(
      (el) => el.textContent,
    );
    expect(menuItemKeys).not.toContain('/cluster/7/overview');
    expect(menuItemKeys[0]).toBe('/cluster/7/host');
  });

  it('groups K8s instances by catalog instead of namespace, with a single request', async () => {
    vi.mocked(listClusters).mockResolvedValue({
      success: true,
      data: [{ id: 7, clusterName: 'test', archType: 'k8s' }],
    } as never);
    vi.mocked(listAllK8sInstances).mockClear();
    vi.mocked(listAllK8sInstances).mockResolvedValue({
      success: true,
      data: [
        {
          id: 1,
          serviceName: 'zookeeper',
          catalog: 'MIDDLEWARE',
          namespace: 'prod',
        },
        {
          id: 2,
          serviceName: 'cert-manager',
          catalog: 'ENVIRONMENT',
          namespace: 'cert-manager',
        },
        {
          id: 3,
          serviceName: 'redis-cluster',
          catalog: 'MIDDLEWARE',
          namespace: 'prod',
        },
      ],
    } as never);

    render(<ClusterLayout />);

    // 实例列表是异步加载的，等分组项渲染出来再断言
    await waitFor(() => {
      const keys = screen
        .getAllByTestId('menu-item')
        .map((el) => el.textContent);
      expect(keys).toContain('cat-MIDDLEWARE');
    });

    const menuItemKeys = screen
      .getAllByTestId('menu-item')
      .map((el) => el.textContent);
    // 分组键是 catalog 而非 namespace
    expect(menuItemKeys).toContain('cat-ENVIRONMENT');
    expect(menuItemKeys).not.toContain('ns-prod');
    // 没有实例的分类不出现
    expect(menuItemKeys).not.toContain('cat-APPLICATION');

    // 不再逐 namespace 拉取，一个集群只发一次实例请求
    expect(vi.mocked(listAllK8sInstances)).toHaveBeenCalledTimes(1);
    expect(vi.mocked(listAllK8sInstances)).toHaveBeenCalledWith(7);
  });
});

describe('ClusterLayout takeover reconciliation', () => {
  beforeEach(() => {
    vi.mocked(listClusters).mockResolvedValue({
      success: true,
      data: [{ id: 7, clusterName: 'test', archType: 'k8s' }],
    } as never);
    vi.mocked(listClusterServices).mockResolvedValue({
      success: true,
      data: [],
    } as never);
  });

  it('flags imported instances whose helm release disappeared', async () => {
    vi.mocked(listAllK8sInstances).mockResolvedValue({
      success: true,
      data: [
        {
          id: 1,
          serviceName: 'zookeeper',
          catalog: 'MIDDLEWARE',
          namespace: 'prod',
          state: 1,
          source: 'IMPORTED',
          missing: true,
        },
        {
          id: 2,
          serviceName: 'apisix',
          catalog: 'MIDDLEWARE',
          namespace: 'apisix',
          state: 1,
          source: 'IMPORTED',
          missing: false,
        },
      ],
    } as never);

    render(<ClusterLayout />);

    await waitFor(() => {
      expect(screen.getByText(/zookeeper（已失联）/)).toBeInTheDocument();
    });
    // 正常实例不加后缀
    expect(screen.getByText('apisix')).toBeInTheDocument();
    const statuses = screen
      .getAllByTestId('badge')
      .map((el) => el.getAttribute('data-status'));
    expect(statuses).toContain('error');
  });
});

describe('ClusterLayout refresh and navigation', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    history.location.pathname = '/cluster/7/host';
    vi.mocked(listClusters).mockResolvedValue({
      success: true,
      data: [{ id: 7, clusterName: 'test', archType: 'physical' }],
    } as never);
    vi.mocked(listClusterServices).mockResolvedValue({
      success: true,
      data: [{ id: 9, serviceName: 'Doris', catalog: 'MIDDLEWARE' }],
    } as never);
  });

  it('ignores a previous cluster response when switching from physical to K8s', async () => {
    let resolvePrevious!: (value: never) => void;
    vi.mocked(listClusterServices).mockReturnValueOnce(
      new Promise((resolve) => {
        resolvePrevious = resolve;
      }),
    );
    const view = render(<ClusterLayout />);
    await waitFor(() => expect(listClusterServices).toHaveBeenCalledWith(7));
    vi.mocked(listClusters).mockResolvedValue({
      success: true,
      data: [{ id: 8, clusterName: 'next', archType: 'k8s' }],
    } as never);
    vi.mocked(listAllK8sInstances).mockResolvedValue({
      success: true,
      data: [{ id: 10, serviceName: 'Redis', catalog: 'MIDDLEWARE' }],
    } as never);
    history.location.pathname = '/cluster/8/host';
    view.rerender(<ClusterLayout />);
    await screen.findByText('Redis');
    await act(async () => {
      resolvePrevious({
        success: true,
        data: [{ id: 9, serviceName: 'Doris', catalog: 'MIDDLEWARE' }],
      } as never);
    });
    expect(screen.queryByText('Doris')).not.toBeInTheDocument();
    expect(listClusterServices).toHaveBeenCalledTimes(1);
    expect(listAllK8sInstances).toHaveBeenCalledWith(8);
  });

  it('shares the polled service list and clears it when switching clusters', async () => {
    const view = render(<ClusterLayout />);
    await waitFor(() =>
      expect(screen.getByTestId('shared-services')).toHaveTextContent('9'),
    );
    vi.mocked(listClusters).mockResolvedValue({
      success: true,
      data: [{ id: 8, clusterName: 'next', archType: 'physical' }],
    } as never);
    let resolveNext!: (value: never) => void;
    vi.mocked(listClusterServices).mockReturnValueOnce(
      new Promise((resolve) => {
        resolveNext = resolve;
      }),
    );
    history.location.pathname = '/cluster/8/overview';
    view.rerender(<ClusterLayout />);
    await waitFor(() => expect(listClusterServices).toHaveBeenCalledWith(8));
    expect(screen.getByTestId('shared-services')).toBeEmptyDOMElement();
    await act(async () => {
      resolveNext({
        success: true,
        data: [{ id: 23, serviceName: 'Doris' }],
      } as never);
    });
    expect(screen.getByTestId('shared-services')).toHaveTextContent('23');
  });

  it('lets users collapse and reopen the responsive sidebar', async () => {
    render(<ClusterLayout />);
    const sider = await screen.findByTestId('cluster-sider');
    expect(sider).toHaveAttribute('data-breakpoint', 'lg');
    fireEvent.click(screen.getByRole('button', { name: '收起集群导航' }));
    expect(sider).toHaveAttribute('data-collapsed', 'true');
    fireEvent.click(screen.getByRole('button', { name: '展开集群导航' }));
    expect(sider).toHaveAttribute('data-collapsed', 'false');
  });

  it('shows a retryable load error rather than a missing cluster', async () => {
    vi.mocked(listClusters).mockRejectedValueOnce(new Error('offline'));
    render(<ClusterLayout />);
    expect(await screen.findByRole('alert')).toHaveTextContent('集群加载失败');
    expect(screen.queryByText(/未找到集群/)).not.toBeInTheDocument();
    fireEvent.click(screen.getByText('重试'));
    expect(await screen.findByTestId('cluster-menu')).toBeInTheDocument();
  });

  it('selects the owning service on a nested route and provides a return link', async () => {
    history.location.pathname = '/cluster/7/service/9/ds-workflow/1/2';
    render(<ClusterLayout />);
    await screen.findByRole('button', { name: 'Doris' });
    expect(screen.getByTestId('cluster-menu')).toHaveAttribute(
      'data-selected',
      '/cluster/7/service/9',
    );
    fireEvent.click(screen.getByRole('button', { name: 'Doris' }));
    expect(history.push).toHaveBeenCalledWith('/cluster/7/service/9');
  });

  it('retains services with a stale warning and pauses hidden or overlapping refreshes', async () => {
    vi.useFakeTimers();
    try {
      let view!: ReturnType<typeof render>;
      await act(async () => {
        view = render(<ClusterLayout />);
      });
      vi.mocked(listClusterServices).mockRejectedValueOnce(
        new Error('offline'),
      );
      await act(async () => {
        await vi.advanceTimersByTimeAsync(3000);
      });
      expect(screen.getByRole('alert')).toHaveTextContent('服务状态刷新失败');
      expect(screen.getByRole('alert')).toHaveTextContent('最近成功更新');
      expect(screen.getByText('Doris')).toBeInTheDocument();
      Object.defineProperty(document, 'hidden', {
        configurable: true,
        value: true,
      });
      await act(async () => {
        await vi.advanceTimersByTimeAsync(6000);
      });
      expect(listClusterServices).toHaveBeenCalledTimes(2);
      vi.mocked(listClusterServices).mockReturnValueOnce(new Promise(() => {}));
      Object.defineProperty(document, 'hidden', {
        configurable: true,
        value: false,
      });
      await act(async () => {
        document.dispatchEvent(new Event('visibilitychange'));
      });
      await act(async () => {
        await vi.advanceTimersByTimeAsync(6000);
      });
      expect(listClusterServices).toHaveBeenCalledTimes(3);
      view.unmount();
      document.dispatchEvent(new Event('visibilitychange'));
      await act(async () => {
        await vi.advanceTimersByTimeAsync(6000);
      });
      expect(listClusterServices).toHaveBeenCalledTimes(3);
    } finally {
      Object.defineProperty(document, 'hidden', {
        configurable: true,
        value: false,
      });
      vi.useRealTimers();
    }
  });
});

describe('DS upgrade sidebar status', () => {
  const ds = {
    id: 17,
    clusterId: 7,
    serviceName: 'DS',
    label: 'DolphinScheduler',
    catalog: 'APPLICATION',
    serviceStateCode: 2,
    alertNum: 3,
    serviceUpgrade: {
      upgradeId: 'upgrade-17',
      upgradeMode: 'STATEFUL_FULL_STOP',
      operationKind: 'UPGRADE',
      phase: 'AWAITING_ACCEPTANCE',
      configRestricted: true,
    },
  };
  beforeEach(() => {
    vi.clearAllMocks();
    history.location.pathname = '/cluster/7/service/17';
    vi.mocked(listClusters).mockResolvedValue({
      success: true,
      data: [{ id: 7, clusterName: 'test', archType: 'physical' }],
    } as never);
    vi.mocked(listClusterServices).mockResolvedValue({
      success: true,
      data: [ds],
    } as never);
  });

  it('gives an open upgrade the tall menu row', async () => {
    render(<ClusterLayout />);
    await screen.findByText('升级待验收');
    const menuRow = screen
      .getAllByTestId('menu-child-label')
      .find((row) => row.textContent?.includes('DolphinScheduler'));
    expect(menuRow).toHaveClass('!min-h-[60px]');
  });

  it('shows orange acceptance stage independently of a green runtime dot and explains alert count', async () => {
    render(<ClusterLayout />);
    expect(await screen.findByText('升级待验收')).toHaveAttribute(
      'data-color',
      'orange',
    );
    expect(screen.getByTestId('badge')).toHaveAttribute(
      'data-status',
      'success',
    );
    expect(
      screen.getByTitle(/运行状态：运行正常；告警数：3/),
    ).toBeInTheDocument();
    expect(listClusterServices).toHaveBeenCalledTimes(1);
  });

  it('refreshes after an older in-flight poll so acceptance cannot be overwritten by its result', async () => {
    vi.useFakeTimers();
    try {
      await act(async () => {
        render(<ClusterLayout />);
      });
      let resolveOld!: (value: never) => void;
      vi.mocked(listClusterServices).mockReturnValueOnce(
        new Promise((resolve) => {
          resolveOld = resolve;
        }),
      );
      await act(async () => {
        await vi.advanceTimersByTimeAsync(3000);
      });
      fireEvent.click(screen.getByText('强制刷新服务'));
      expect(listClusterServices).toHaveBeenCalledTimes(2);
      vi.mocked(listClusterServices).mockResolvedValue({
        success: true,
        data: [
          {
            ...ds,
            serviceUpgrade: {
              ...ds.serviceUpgrade,
              phase: 'SUCCEEDED',
              configRestricted: false,
            },
          },
        ],
      } as never);
      await act(async () => {
        resolveOld({ success: true, data: [ds] } as never);
      });
      expect(listClusterServices).toHaveBeenCalledTimes(3);
      expect(screen.queryByText('升级验收通过')).not.toBeInTheDocument();
      const menuRow = screen
        .getAllByTestId('menu-child-label')
        .find((row) => row.textContent?.startsWith('DolphinScheduler'));
      expect(menuRow).not.toHaveClass('!min-h-[60px]');
      expect(screen.getByTestId('badge')).toHaveAttribute(
        'data-status',
        'success',
      );
      expect(screen.queryByText('升级待验收')).not.toBeInTheDocument();
    } finally {
      vi.useRealTimers();
    }
  });

  it('keeps the previous data and shows a failure when forced refresh fails', async () => {
    render(<ClusterLayout />);
    await screen.findByText('升级待验收');
    vi.mocked(listClusterServices).mockResolvedValueOnce({
      success: false,
      errorMessage: 'unavailable',
    } as never);
    fireEvent.click(screen.getByText('强制刷新服务'));
    expect(await screen.findByRole('alert')).toHaveTextContent(
      '服务状态刷新失败',
    );
    expect(screen.getByText('升级待验收')).toBeInTheDocument();
  });
});
