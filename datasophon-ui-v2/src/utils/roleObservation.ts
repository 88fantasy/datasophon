export interface RoleObservationView {
  label: string;
  state:
    | 'running'
    | 'stopped'
    | 'warning'
    | 'unknown'
    | 'decommissioning'
    | 'decommissioned';
  color: 'success' | 'error' | 'warning' | 'default';
  reason?: string;
  registration?: string;
  time?: string;
}

const states: Record<number, RoleObservationView> = {
  1: { label: '正在运行', state: 'running', color: 'success' },
  2: { label: '停止', state: 'stopped', color: 'error' },
  3: { label: '告警', state: 'warning', color: 'warning' },
  4: { label: '退役中', state: 'decommissioning', color: 'warning' },
  5: { label: '已退役', state: 'decommissioned', color: 'default' },
  0: { label: '未知', state: 'unknown', color: 'default' },
};

// 兼容未收敛原因码的服务端。只显示本地文案，绝不回显接口原文。
const reasons: Record<string, string> = {
  PROBE_EXCEPTION: '探测异常',
  INVALID_REQUEST: '探测请求无效',
  WORKER_NOT_REGISTERED: 'Worker 未注册',
  WORKER_OVERLOADED: 'Worker 过载',
  CLIENT_SETUP_FAILED: '探测客户端初始化失败',
  MISSING_CONTRACT_FIELDS: '探测响应缺少必要字段',
  INVALID_REPLY: '探测响应无效',
  INVALID_COMMAND: '探测命令无效',
  PROCESS_START_FAILED: '探测进程启动失败',
  PROCESS_TIMEOUT: '探测进程超时',
  EXECUTION_ERROR: '探测执行异常',
  OTELCOLLECTOR_0_157_0_STATUS: '采集器状态无法确认',
  TRANSPORT_CANCELLED: '通信已取消',
  TRANSPORT_UNKNOWN: '通信异常',
  TRANSPORT_INVALID_ARGUMENT: '通信参数无效',
  TRANSPORT_DEADLINE_EXCEEDED: '通信超时',
  TRANSPORT_NOT_FOUND: '通信目标不存在',
  TRANSPORT_ALREADY_EXISTS: '通信资源已存在',
  TRANSPORT_PERMISSION_DENIED: '通信权限不足',
  TRANSPORT_RESOURCE_EXHAUSTED: '通信资源耗尽',
  TRANSPORT_FAILED_PRECONDITION: '通信前置条件未满足',
  TRANSPORT_ABORTED: '通信已中止',
  TRANSPORT_OUT_OF_RANGE: '通信参数超出范围',
  TRANSPORT_UNIMPLEMENTED: '对端不支持此探测',
  TRANSPORT_INTERNAL: '通信内部错误',
  TRANSPORT_UNAVAILABLE: '通信不可用',
  TRANSPORT_DATA_LOSS: '通信数据丢失',
  TRANSPORT_UNAUTHENTICATED: '通信认证失败',
};

export function roleObservation(
  role: DATASOPHON.RoleObservation,
): RoleObservationView {
  const { serviceRoleStateCode: code, lastProbeStatus, probeValid } = role;
  const registered = states[code ?? 0] ?? states[0];
  if (
    code === 4 ||
    code === 5 ||
    (lastProbeStatus == null && probeValid == null)
  ) {
    return registered;
  }

  if (
    probeValid !== false &&
    (lastProbeStatus === 'RUNNING' || lastProbeStatus === 'STOPPED')
  ) {
    const probe = lastProbeStatus === 'RUNNING' ? states[1] : states[2];
    if (registered.state === probe.state) return probe;
    // 命令和告警可以独立改变登记状态，不能把旧探测当成当前健康结论。
    return {
      ...states[3],
      label: `最近探测 ${probe.label}`,
      registration: registered.label,
    };
  }

  const reason = role.lastProbeReason;
  return {
    ...states[0],
    label: '探测未知',
    reason:
      typeof reason === 'string' && Object.hasOwn(reasons, reason)
        ? reasons[reason]
        : '原因未知',
    registration: registered.label,
    time: role.lastReliableTime || undefined,
  };
}
