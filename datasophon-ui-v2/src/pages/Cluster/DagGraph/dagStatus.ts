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
