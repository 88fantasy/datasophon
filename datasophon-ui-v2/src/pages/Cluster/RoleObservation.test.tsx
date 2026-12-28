import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { App, ConfigProvider, Modal, Table, type TableProps } from 'antd';
import {
  cloneElement,
  type ReactElement,
  type ReactNode,
  useEffect,
  useState,
} from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { listClusters } from '@/services/cluster';
import { getHostRoles, listClusterHosts } from '@/services/host';
import {
  getServiceRoleGroupList,
  getServiceRoleTypeList,
  listClusterServices,
  listServiceRoleInstances,
} from '@/services/service';
import RoleListModal from './HostManage/components/RoleListModal';
import InstanceTab from './ServiceInstance/Instance';
import ClusterTopology from './Topology';

// Vitest 不能直接加载 ProComponents 的 CommonJS 入口。保留页面的请求、列渲染和弹窗开关逻辑。
vi.mock('@ant-design/pro-components', () => ({
  ProTable: ({
    columns,
    request,
  }: {
    columns: TableProps<Row>['columns'];
    request: (params: object) => Promise<{ data: Row[] }>;
  }) => {
    const [data, setData] = useState<Row[]>([]);
    useEffect(() => {
      request({}).then((page) => setData(page.data));
    }, []);
    return (
      <Table
        rowKey="id"
        columns={columns}
        dataSource={data}
        pagination={false}
      />
    );
  },
  ModalForm: ({
    trigger,
    modalProps,
    onOpenChange,
    children,
  }: {
    modalProps: React.ComponentProps<typeof Modal>;
    trigger: ReactElement<{ onClick: () => void }>;
    onOpenChange: (open: boolean) => void;
    children: ReactNode;
  }) => {
    const [open, setOpen] = useState(false);
    function change(next: boolean) {
      setOpen(next);
      onOpenChange(next);
    }
    return (
      <>
        {cloneElement(trigger, { onClick: () => change(true) })}
        <Modal {...modalProps} open={open} onCancel={() => change(false)}>
          {children}
        </Modal>
      </>
    );
  },
}));
vi.mock('./ServiceInstance/components/AddRoleGroupModal', () => ({
  default: () => null,
}));
vi.mock('./ServiceInstance/components/AssignRoleGroupModal', () => ({
  default: () => null,
}));
vi.mock('@umijs/max', async () => ({
  useParams: () => ({ clusterId: '7' }),
  useRequest: (await import('@ahooksjs/use-request')).default,
  history: { push: vi.fn() },
}));
vi.mock('@/services/cluster', () => ({ listClusters: vi.fn() }));
vi.mock('@/services/host', () => ({
  getHostRoles: vi.fn(),
  listClusterHosts: vi.fn(),
}));
vi.mock('@/services/service', () => ({
  getServiceRoleTypeList: vi.fn(),
  getServiceRoleGroupList: vi.fn(),
  listServiceRoleInstances: vi.fn(),
  listClusterServices: vi.fn(),
}));
vi.mock('./Topology/TopologyScene', () => ({ default: () => null }));
vi.mock('./Topology/TopologyPlan', () => ({ default: () => null }));

const role = {
  id: 41,
  serviceRoleName: 'DataNode',
  serviceId: 8,
  roleGroupId: 1,
  clusterId: 7,
  hostname: 'node-1',
  serviceRoleState: 'RUNNING',
  serviceRoleStateCode: 1,
  createTime: '2020-01-01 00:00:00',
};
const time = '2026-12-27 10:00:00';
const lost = {
  lastProbeStatus: 'UNKNOWN',
  probeValid: false,
  lastProbeReason: 'TRANSPORT_UNAVAILABLE',
  lastReliableTime: time,
  observationSeq: 2,
} as const;
const stopped = { serviceRoleState: 'STOP', serviceRoleStateCode: 2 };
const restored = {
  lastProbeStatus: 'RUNNING',
  probeValid: true,
  lastProbeReason: 'NO_CONTRACT_EXIT_ZERO',
  lastReliableTime: '2026-12-27 10:20:00',
  observationSeq: 5,
} as const;

type Row = DATASOPHON.ServiceRoleInstanceInfo;
const cases: [string, Partial<Row>, string[]][] = [
  ['旧 JSON', {}, ['正在运行']],
  ['未巡检', { ...stopped, probeValid: null, lastProbeStatus: null }, ['停止']],
  [
    '首次未知',
    {
      ...lost,
      lastReliableTime: null,
      lastProbeReason: 'WORKER_NOT_REGISTERED',
    },
    ['探测未知', 'Worker 未注册', '当前登记状态 正在运行'],
  ],
  [
    'Worker 过载拒绝探测',
    { ...lost, lastProbeReason: 'WORKER_OVERLOADED' },
    [
      '探测未知',
      'Worker 过载',
      '当前登记状态 正在运行',
      `上次有效探测时间 ${time}`,
    ],
  ],
  [
    '过载原因码带附加文本',
    { ...lost, lastProbeReason: 'WORKER_OVERLOADED detail' },
    [
      '探测未知',
      '原因未知',
      '当前登记状态 正在运行',
      `上次有效探测时间 ${time}`,
    ],
  ],
  [
    '运行后失联',
    lost,
    [
      '探测未知',
      '通信不可用',
      '当前登记状态 正在运行',
      `上次有效探测时间 ${time}`,
    ],
  ],
  [
    '停止登记与上次有效探测时间相互独立',
    { ...lost, ...stopped },
    ['探测未知', '通信不可用', '当前登记状态 停止', `上次有效探测时间 ${time}`],
  ],
  [
    '真实停止',
    { ...stopped, probeValid: true, lastProbeStatus: 'STOPPED' },
    ['停止'],
  ],
  [
    '停机后失联',
    {
      ...lost,
      ...stopped,
      lastProbeReason: 'TRANSPORT_DEADLINE_EXCEEDED',
      lastReliableTime: '2026-12-27 10:10:00',
    },
    [
      '探测未知',
      '通信超时',
      '当前登记状态 停止',
      '上次有效探测时间 2026-12-27 10:10:00',
    ],
  ],
  [
    '告警登记后失联',
    { ...lost, serviceRoleState: 'EXISTS_ALARM', serviceRoleStateCode: 3 },
    ['探测未知', '通信不可用', '当前登记状态 告警', `上次有效探测时间 ${time}`],
  ],
  ['恢复运行', restored, ['正在运行']],
  [
    '退役中',
    { ...lost, serviceRoleState: 'DECOMMISSIONING', serviceRoleStateCode: 4 },
    ['退役中'],
  ],
  [
    '已退役',
    { ...lost, serviceRoleState: 'DECOMMISSIONED', serviceRoleStateCode: 5 },
    ['已退役'],
  ],
  [
    '旧接口原始错误',
    {
      ...lost,
      lastProbeReason: 'TRANSPORT_UNAVAILABLE /tmp/error\n at Status.run()',
    },
    [
      '探测未知',
      '原因未知',
      '当前登记状态 正在运行',
      `上次有效探测时间 ${time}`,
    ],
  ],
  [
    '最近探测后有停止命令',
    { ...restored, ...stopped },
    ['最近探测 正在运行', '当前登记状态 停止'],
  ],
];

function mockRole(changes: Partial<Row>) {
  const data = [{ ...role, ...changes }];
  vi.mocked(getHostRoles).mockResolvedValue({ data });
  vi.mocked(listServiceRoleInstances).mockResolvedValue({
    success: true,
    data: { data, total: 1 },
  });
}

function openHost() {
  fireEvent.click(screen.getByText('打开角色'));
}

const modal = (
  <RoleListModal
    clusterId={7}
    hostname="node-1"
    trigger={<button type="button">打开角色</button>}
  />
);

describe('角色 41 的三入口展示', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(listClusters).mockResolvedValue({
      data: [
        { id: 7, clusterName: '测试', clusterCode: 'qa', archType: 'physical' },
      ],
    });
    vi.mocked(listClusterHosts).mockResolvedValue({
      data: {
        records: [
          { id: 3, clusterId: 7, hostname: role.hostname, ip: '10.0.0.1' },
        ],
        total: 1,
      },
    });
    vi.mocked(listClusterServices).mockResolvedValue({
      success: true,
      data: [
        {
          id: 8,
          clusterId: 7,
          serviceName: 'HDFS',
          label: 'HDFS',
          serviceState: 'RUNNING',
          serviceStateCode: 2,
          needRestart: false,
          frameServiceId: 1,
          sortNum: 1,
          alertNum: 0,
          catalog: 'storage',
        },
      ],
    });
    vi.mocked(getServiceRoleTypeList).mockResolvedValue({
      success: true,
      data: [],
    });
    vi.mocked(getServiceRoleGroupList).mockResolvedValue({
      success: true,
      data: [],
    });
  });
  afterEach(cleanup);

  it.each(cases)('%s', async (_, changes, expected) => {
    mockRole(changes);
    render(
      <ConfigProvider theme={{ token: { motion: false } }}>
        <App>
          <InstanceTab clusterId={7} instanceId={8} />
          {modal}
          <ClusterTopology />
        </App>
      </ConfigProvider>,
    );
    openHost();
    fireEvent.click(await screen.findByLabelText('查看10.0.0.1'));
    fireEvent.click(await screen.findByLabelText('查看HDFS'));
    await waitFor(() =>
      expect(screen.queryAllByLabelText('角色状态')).toHaveLength(3),
    );
    for (const entry of [
      screen.getByRole('table'),
      screen.getByRole('dialog'),
      screen.getByLabelText('资源详情'),
    ]) {
      expect(entry).toHaveTextContent('DataNode');
      const status = within(entry).getByLabelText('角色状态');
      expect(status).toBeVisible();
      expect(status.textContent).toBe(expected.join(''));
      expect(status).not.toHaveTextContent(
        /上次可靠状态|确认时间|2020-01-01|\/tmp|Status.run/,
      );
    }
  });

  it('仅打开时请求，关闭再打开刷新并清除失联信息', async () => {
    mockRole(lost);
    render(
      <ConfigProvider theme={{ token: { motion: false } }}>
        {modal}
      </ConfigProvider>,
    );
    expect(getHostRoles).not.toHaveBeenCalled();
    openHost();
    expect(await screen.findByText('探测未知')).toBeVisible();
    fireEvent.click(
      within(screen.getByRole('dialog')).getByRole('button', {
        name: /Close|关闭/,
      }),
    );
    await waitFor(() =>
      expect(screen.queryByText('探测未知')).not.toBeInTheDocument(),
    );
    mockRole(restored);
    openHost();
    expect(await screen.findByText('正在运行')).toBeVisible();
    expect(getHostRoles).toHaveBeenCalledTimes(2);
    expect(screen.getByLabelText('角色状态').textContent).toBe('正在运行');
  });
});
