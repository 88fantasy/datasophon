/**
 * DAG 节点状态常量与图标渲染（6a/6b 共享）。
 * 从 datasophon-ui/src/components/DagModal/status.tsx 迁移。
 */
import { blue, gold, green, red } from '@ant-design/colors';
import {
  CheckCircleOutlined,
  ClockCircleOutlined,
  CloseCircleOutlined,
  ExclamationCircleOutlined,
  LoadingOutlined,
} from '@ant-design/icons';
import React from 'react';

export const T_PENDING = 'PENDING';
export const T_RUNNING = 'RUNNING';
export const T_SUCCESS = 'SUCCESS';
export const T_FAILED = 'FAILED';
export const T_CANCEL = 'CANCEL';

type DagStatus = DATASOPHON.DagStatus;

export const invokeGenStatusDom = ({ val }: { val: DagStatus | string }) => {
  const statusIcon: Record<
    string,
    { com: React.ElementType; style?: React.CSSProperties; status?: string }
  > = {
    [T_SUCCESS]: { com: CheckCircleOutlined, style: { color: green.primary } },
    [T_FAILED]: {
      com: ExclamationCircleOutlined,
      style: { color: red.primary },
      status: 'exception',
    },
    [T_CANCEL]: { com: CloseCircleOutlined, style: { color: gold.primary } },
    [T_PENDING]: { com: ClockCircleOutlined },
  };

  const config = statusIcon[val] ?? {
    com: LoadingOutlined,
    style: { color: blue.primary },
    status: 'active',
  };

  const Com = config.com;
  return {
    com: React.createElement(Com, {
      className: 'text-[16px] cursor-pointer',
      ...config,
    }),
    status: config.status,
  };
};

const reasons = new Map<string, string>([
  ['WORKER_NOT_REGISTERED', '等待 Worker 重新注册'],
  ['TIMEOUT', '回执查询超时'],
  ['UNSUPPORTED', 'Worker 不支持回执查询'],
  ['NOT_FOUND', '查无回执，无法确认是否执行'],
  ['NOT_SENT', '未确认派发，未重发'],
  ['RUNNING', 'Worker 仍在执行'],
  ['EVIDENCE_CONFLICT', '回执与任务记录不一致'],
  ['UPGRADE_REVIEW', '升级流程占用，请在升级面板核查'],
  ['UPGRADE_GRAPH_BLOCKED', '同一任务中有节点涉及升级，请人工核查'],
  ['UPGRADE_CONFLICT', '命令或回执与升级台账冲突，已暂停推进'],
  ['UPGRADE_STALE', '升级尝试已变更，旧命令已隔离'],
  ['UPGRADE_REVOKED', '升级命令已撤销或收口，禁止重放'],
  ['UPGRADE_ROLLBACK', '升级正在回滚，请在升级面板核查'],
  ['UPGRADE_OPERATOR_STOP', '升级期间已申请人工停止，禁止自动重启'],
  ['UPGRADE_LOCK_BUSY', '升级执行锁正被占用，等待核查'],
  ['UPGRADE_LOCK_LOST', '无法确认升级执行锁，已暂停推进'],
  ['INSTALL_RECOVERY_DISABLED', '安装恢复已关闭，待人工核查'],
  ['INSTALL_DIGEST_MISMATCH', '安装包摘要与目标版本不符'],
  ['INSTALL_INCOMPLETE', '安装目录或程序文件不完整'],
  ['INSTALL_LINK_MISMATCH', '当前软链未指向目标版本'],
  ['POST_INSTALL_FAILED', '安装后置动作失败或产物不符'],
  ['INSTALL_CONFIG_CHANGED', '安装配置与原快照不符'],
  ['INSTALL_OWNERSHIP_CONFLICT', '存在升级占用或安装归属冲突'],
  ['RESTART_RECOVERY_DISABLED', '重启恢复已关闭，待人工核查'],
  ['RESTART_OWNERSHIP_CONFLICT', '存在升级占用或重启归属冲突'],
  ['RESTART_ORIGINAL_ALIVE', '原进程尚未确认退出'],
  ['RESTART_PROCESS_CHANGED', '新进程身份与启动记录不符'],
  ['RESTART_NOT_READY', '新进程尚未就绪'],
  ['RESTART_CONFIG_CHANGED', '重启配置与目标版本不符'],
  ['RESTART_SUPERSEDED', '已有更新的重启任务，旧结果已隔离'],
  ['STEP_UNCONFIRMED', '还有步骤未确认'],
  ['CONFIG_MISSING', '缺少原配置组信息'],
  ['READY', '后继已就绪，等待调度'],
]);

/** 只显示本地白名单文案，不回显服务端错误或无效时间。 */
export function reconciliationText(evidence: DATASOPHON.Reconciliation) {
  const reason = reasons.get(evidence.reasonCode) ?? '执行结果尚未确认';
  const time = evidence.evidenceTime;
  const shown =
    time && /^\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}(?:\.\d+)?$/.test(time)
      ? time.slice(0, 19).replace('T', ' ')
      : '暂无';
  return { reason, time: shown };
}
