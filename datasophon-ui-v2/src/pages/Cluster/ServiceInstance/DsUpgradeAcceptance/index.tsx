import { useModel } from '@umijs/max';
import { Alert, Button, Checkbox, Modal, Space } from 'antd';
import { useCallback, useContext, useEffect, useRef, useState } from 'react';
import DsUpgradePhaseTag, {
  isAcceptedUpgrade,
} from '@/components/DsUpgradePhaseTag';
import ClusterContext from '@/context/ClusterContext';
import {
  confirmDsUpgradeAcceptance,
  getCurrentDsUpgrade,
} from '@/services/dsUpgrade';

const eligible = (status: DATASOPHON.DsUpgradeStatus | null) =>
  status?.operationKind === 'UPGRADE' && status.phase === 'AWAITING_ACCEPTANCE';
const errorText = (error: unknown, fallback: string) =>
  error instanceof Error ? error.message : fallback;

interface Props {
  clusterId: number;
  instanceId: number;
  onAccepted: () => Promise<void>;
}

export default function DsUpgradeAcceptance({
  clusterId,
  instanceId,
  onAccepted,
}: Props) {
  const cluster = useContext(ClusterContext);
  const { initialState } = useModel('@@initialState');
  const user = initialState?.currentUser;
  const canManage = Boolean(
    user &&
      (user.id === 1 ||
        user.access === 'admin' ||
        (cluster?.clusterInfo.id === clusterId &&
          cluster.clusterInfo.clusterManagerList?.some(
            (m) => m.id === user.id,
          ))),
  );
  const polledPhase =
    cluster?.clusterId === clusterId
      ? cluster.serviceList?.find((service) => service.id === instanceId)
          ?.dsUpgrade?.phase
      : undefined;
  const previousPolledPhase = useRef(polledPhase);
  const scope = `${clusterId}/${instanceId}/${user?.id}/${canManage}`;
  const scopeRef = useRef(scope);
  scopeRef.current = scope;
  const active = useRef(true);
  const requestId = useRef(0);
  const busy = useRef(false);
  const [status, setStatus] = useState<DATASOPHON.DsUpgradeStatus | null>(null);
  const [loading, setLoading] = useState(false);
  const [working, setWorking] = useState(false);
  const [loadError, setLoadError] = useState('');
  const [actionError, setActionError] = useState('');
  const [confirmation, setConfirmation] =
    useState<DATASOPHON.DsUpgradeStatus | null>(null);
  const [acknowledged, setAcknowledged] = useState(false);
  const confirmationRef = useRef(confirmation);
  confirmationRef.current = confirmation;

  const load = useCallback(async () => {
    const id = ++requestId.current;
    setLoading(true);
    setLoadError('');
    try {
      const response = await getCurrentDsUpgrade(clusterId, instanceId);
      if (!response.success) {
        throw new Error(response.errorMessage || '升级状态获取失败');
      }
      const next = response.data;
      if (
        next &&
        (next.clusterId !== clusterId || next.serviceInstanceId !== instanceId)
      ) {
        throw new Error('升级记录与当前服务实例不一致');
      }
      if (
        !active.current ||
        scopeRef.current !== scope ||
        id !== requestId.current
      )
        return null;
      setStatus(next);
      return next;
    } catch (error) {
      if (
        active.current &&
        scopeRef.current === scope &&
        id === requestId.current
      ) {
        setLoadError(errorText(error, '升级状态获取失败'));
      }
      return null;
    } finally {
      if (
        active.current &&
        scopeRef.current === scope &&
        id === requestId.current
      )
        setLoading(false);
    }
  }, [clusterId, instanceId, scope]);

  useEffect(() => {
    active.current = true;
    setStatus(null);
    setConfirmation(null);
    setAcknowledged(false);
    setActionError('');
    setLoadError('');
    setWorking(false);
    busy.current = false;
    if (canManage) void load();
    return () => {
      active.current = false;
      ++requestId.current;
    };
  }, [canManage, load]);

  useEffect(() => {
    if (previousPolledPhase.current === polledPhase) return;
    previousPolledPhase.current = polledPhase;
    // The list may observe an external acceptance or rollback while this page stays open.
    if (canManage && !busy.current) {
      setConfirmation(null);
      setAcknowledged(false);
      void load();
    }
  }, [canManage, polledPhase, load]);

  const openConfirmation = async () => {
    if (busy.current || !canManage) return;
    busy.current = true;
    setWorking(true);
    setActionError('');
    const latest = await load();
    if (!active.current || scopeRef.current !== scope) return;
    if (eligible(latest)) {
      setAcknowledged(false);
      setConfirmation(latest);
    }
    busy.current = false;
    setWorking(false);
  };

  const accept = async () => {
    if (
      !active.current ||
      scopeRef.current !== scope ||
      confirmationRef.current !== confirmation ||
      busy.current ||
      !canManage ||
      !acknowledged ||
      !eligible(confirmation)
    ) {
      return;
    }
    const attempt = confirmation;
    if (!attempt) return;
    busy.current = true;
    setWorking(true);
    setActionError('');
    try {
      const response = await confirmDsUpgradeAcceptance(
        clusterId,
        attempt.upgradeId,
      );
      if (!response.success) {
        throw new Error(response.errorMessage || '确认验收失败');
      }
      if (
        response.data.phase !== 'SUCCEEDED' ||
        response.data.upgradeId !== attempt.upgradeId ||
        response.data.clusterId !== clusterId ||
        response.data.serviceInstanceId !== instanceId
      ) {
        throw new Error('验收响应未确认成功，请刷新状态核实');
      }
      if (!active.current || scopeRef.current !== scope) return;
      setStatus(response.data);
      setConfirmation(null);
      await load();
      if (!active.current || scopeRef.current !== scope) return;
      try {
        await onAccepted();
      } catch {
        if (active.current && scopeRef.current === scope) {
          setActionError('验收已通过，但服务详情或侧栏刷新失败，请刷新页面');
        }
      }
    } catch (error) {
      if (!active.current || scopeRef.current !== scope) return;
      setActionError(errorText(error, '确认验收失败，请核对当前状态'));
      const latest = await load();
      if (!active.current || scopeRef.current !== scope) return;
      if (
        latest &&
        (!eligible(latest) || latest.upgradeId !== attempt.upgradeId)
      ) {
        setConfirmation(null);
      }
    } finally {
      if (active.current && scopeRef.current === scope) {
        busy.current = false;
        setWorking(false);
      }
    }
  };

  if (!canManage || (isAcceptedUpgrade(status) && !loadError && !actionError))
    return null;
  return (
    <Space orientation="vertical" size="small" aria-label="DS 升级验收">
      {loadError && (
        <Alert
          type="error"
          title="升级状态获取失败"
          description={loadError}
          action={
            <Button onClick={() => void load()} disabled={working}>
              重试
            </Button>
          }
        />
      )}
      {status && !isAcceptedUpgrade(status) ? (
        <Space wrap>
          <DsUpgradePhaseTag
            phase={status.phase}
            operationKind={status.operationKind}
          />
          <span>
            {status.sourceProgramVersion ?? '—'} →{' '}
            {status.targetProgramVersion ?? '—'}
          </span>
          <span>数据库：{status.observedSchemaVersion ?? '待核实'}</span>
          {eligible(status) && (
            <Button
              type="primary"
              onClick={() => void openConfirmation()}
              loading={working}
              disabled={loading || Boolean(loadError)}
            >
              确认验收
            </Button>
          )}
          <Button onClick={() => void load()} disabled={working || loading}>
            刷新状态
          </Button>
          {status.acceptedBy && (
            <span>
              验收人：{status.acceptedBy} {status.acceptedTime}
            </span>
          )}
          {status.lastError && <span role="alert">{status.lastError}</span>}
        </Space>
      ) : loading && !status ? (
        <span>正在查询升级状态…</span>
      ) : null}
      {actionError && <Alert type="error" title={actionError} />}
      <Modal
        title="确认 DS 升级验收"
        open={Boolean(confirmation)}
        onCancel={() => {
          if (!busy.current) setConfirmation(null);
        }}
        onOk={() => void accept()}
        okText="确认通过验收"
        cancelText="取消"
        okButtonProps={{
          disabled: !acknowledged || Boolean(loadError) || !canManage,
        }}
        cancelButtonProps={{ disabled: working }}
        confirmLoading={working}
        closable={!working}
        mask={{ closable: !working }}
      >
        <p>
          集群：{cluster?.clusterInfo.clusterName ?? clusterId}；DS 服务实例：
          {instanceId}
        </p>
        <p>升级编号：{confirmation?.upgradeId}</p>
        <p>
          版本：{confirmation?.sourceProgramVersion} →{' '}
          {confirmation?.targetProgramVersion}
        </p>
        <p>确认后，平台版本将切换到目标版本并解除升级保护。</p>
        <Checkbox
          checked={acknowledged}
          onChange={(e) => setAcknowledged(e.target.checked)}
          disabled={working}
        >
          我已完成业务、数据及角色运行状态核验，确认通过此次升级验收
        </Checkbox>
      </Modal>
    </Space>
  );
}
