import { Alert, Badge, Space, Tag } from 'antd';
import DsUpgradePhaseTag, {
  isAcceptedUpgrade,
} from '@/components/DsUpgradePhaseTag';
import { serviceStatePresentation } from '@/utils/serviceState';

export default function ServiceInfoHeader({
  service,
}: {
  service: DATASOPHON.ServiceInstanceInfo;
}) {
  const runtime = serviceStatePresentation(service.serviceStateCode);
  const summary = service.serviceName === 'DS' ? service.dsUpgrade : null;
  const timeLabel =
    service.versionTimeType === 'UPGRADE'
      ? '升级时间'
      : service.versionTimeType === 'INSTALL'
        ? '安装时间'
        : '安装/升级时间';
  return (
    <section aria-label="服务信息" style={{ marginBottom: 16 }}>
      <Space wrap>
        <strong>{service.label || service.serviceName}</strong>
        <Tag title="平台登记版本">
          {service.registeredProgramVersion
            ? `v${service.registeredProgramVersion}`
            : '版本未知'}
        </Tag>
        <span>
          {timeLabel}：{service.versionTime ?? '未知'}
        </span>
        <Badge status={runtime.status} text={`运行状态：${runtime.text}`} />
        {summary && (
          <DsUpgradePhaseTag
            phase={summary.phase}
            operationKind={summary.operationKind}
          />
        )}
        {summary && !isAcceptedUpgrade(summary) && (
          <>
            <span>
              {summary.operationKind === 'INSTALL' ? '安装' : '升级'}版本：
              {summary.sourceProgramVersion ?? '—'} →{' '}
              {summary.targetProgramVersion ?? '—'}
            </span>
            <span>
              已观测 schema：{summary.observedSchemaVersion ?? '待核实'}
            </span>
            <span>升级记录更新于：{summary.updateTime ?? '未知'}</span>
          </>
        )}
      </Space>
      {summary?.configRestricted && (
        <Alert
          style={{ marginTop: 8 }}
          type="warning"
          showIcon
          title="配置受升级保护限制"
          description={
            summary.phase === 'AWAITING_ACCEPTANCE'
              ? '当前升级待管理员确认验收；确认后将更新平台登记版本并解除升级期间的配置限制。'
              : '当前尝试尚未收口，配置修改受限；请联系管理员处理当前阶段。'
          }
        />
      )}
    </section>
  );
}
