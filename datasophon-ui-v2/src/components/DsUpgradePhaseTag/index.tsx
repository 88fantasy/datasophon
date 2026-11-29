import { Tag } from 'antd';

const phases: Record<string, string> = {
  PREPARED: '准备完成',
  STOPPING_OLD_ROLES: '停止旧版角色',
  MIGRATING_SCHEMA: '迁移数据库',
  SCHEMA_MIGRATED: '数据库迁移完成',
  PREPARING_NODES: '准备节点',
  INSTALLING_TARGET: '安装新版',
  CONFIGURING_TARGET: '配置新版',
  INITIALIZING_SCHEMA: '初始化数据库',
  VERIFYING_SCHEMA: '校验数据库',
  STARTING_TARGET: '启动新版',
  AWAITING_ACCEPTANCE: '升级待验收',
  STOPPING_OPERATOR: '正在受控停止',
  STOPPED_OPERATOR: '已受控停止',
  SUCCEEDED: '升级验收通过',
  FAILED: '升级失败',
  INDETERMINATE: '升级结果待核实',
  ROLLBACK_STOPPING_TARGET: '回滚：停止新版',
  ROLLBACK_WAIT_BACKUP_RESTORE: '回滚：等待恢复备份',
  ROLLBACK_RESTORING_NODES: '回滚：恢复节点',
  ROLLBACK_STARTING_OLD: '回滚：启动旧版',
  ROLLED_BACK: '已回滚',
};

interface Props {
  phase: string;
  operationKind: string;
  compact?: boolean;
}

export const isAcceptedUpgrade = (
  status: Pick<Props, 'phase' | 'operationKind'> | null | undefined,
) => status?.operationKind === 'UPGRADE' && status.phase === 'SUCCEEDED';

export default function DsUpgradePhaseTag({
  phase,
  operationKind,
  compact,
}: Props) {
  if (isAcceptedUpgrade({ phase, operationKind })) return null;
  const install = operationKind === 'INSTALL';
  const problem = [
    'FAILED',
    'INDETERMINATE',
    'STOPPING_OPERATOR',
    'STOPPED_OPERATOR',
  ].includes(phase);
  const known = Object.hasOwn(phases, phase);
  const text =
    install && phase === 'SUCCEEDED'
      ? '安装完成'
      : install && phase === 'FAILED'
        ? '安装失败'
        : install && phase === 'INDETERMINATE'
          ? '安装结果待核实'
          : (phases[phase] ?? `阶段未知（${phase}）`);
  const color =
    problem || !known
      ? 'error'
      : phase === 'AWAITING_ACCEPTANCE'
        ? 'orange'
        : phase === 'SUCCEEDED'
          ? 'success'
          : phase === 'ROLLED_BACK'
            ? 'default'
            : 'blue';
  const label = !compact
    ? text
    : problem || !known
      ? '异常需处理'
      : phase === 'AWAITING_ACCEPTANCE'
        ? '升级待验收'
        : phase === 'SUCCEEDED' || phase === 'ROLLED_BACK'
          ? text
          : phase.startsWith('ROLLBACK_')
            ? '回滚中'
            : install
              ? '安装中'
              : '升级中';
  return (
    <Tag color={color} title={text} style={{ marginInlineEnd: 0 }}>
      {label}
    </Tag>
  );
}
