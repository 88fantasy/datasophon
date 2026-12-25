import { history, useModel } from '@umijs/max';
import {
  Alert,
  Button,
  Checkbox,
  Drawer,
  Input,
  Modal,
  Space,
  Tag,
} from 'antd';
import {
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import ClusterContext from '@/context/ClusterContext';
import {
  type ReconcileResult,
  serviceUpgradeApi,
  type UpgradeAction,
  type UpgradeStatus,
  upgradeError,
} from '@/services/serviceUpgrade';
import { canManageCluster } from '@/utils/clusterPermission';
import {
  isFailedPhase,
  isTerminalPhase,
  upgradePhaseText,
  useUpgradeText,
  versionChange,
} from '@/utils/upgradeText';
import { useUpgradeAction } from '../../_shared/useUpgradeAction';
import ServiceUpgradeWizard from '../ServiceUpgradeWizard';
import { dialogProps, useUpgradeConfirmation } from '../useUpgradeConfirmation';

interface Props {
  service: DATASOPHON.ServiceInstanceInfo;
  onRefresh: () => Promise<void>;
}

type Action = UpgradeAction | 'reconcile';
const actionLabels = {
  cancel: 'cancelAttempt',
  'close-failed-install': 'closeInstall',
  'acceptance-confirmation': 'accept',
  'rollback/stop-confirmation': 'stopTarget',
  'rollback/restore-confirmation': 'restore',
  'rollback/execute': 'executeRollback',
  reconcile: 'reconcile',
} as const;

function attachedCommand(status: UpgradeStatus) {
  return status.phase === 'STOPPING_OPERATOR'
    ? status.operatorStopCommandId
    : status.commandId;
}

function availableActions(status: UpgradeStatus): Action[] {
  const { phase, operationKind, upgradeMode } = status;
  if (isTerminalPhase(phase)) return [];
  const actions: Action[] = [];
  if (operationKind === 'INSTALL' && status.commandId)
    actions.push('close-failed-install');
  if (operationKind === 'UPGRADE') {
    if (phase === 'PREPARED') actions.push('cancel');
    if (phase === 'AWAITING_ACCEPTANCE')
      actions.push('acceptance-confirmation');

    const canStop =
      isFailedPhase(phase) ||
      [
        'AWAITING_ACCEPTANCE',
        'STOPPED_OPERATOR',
        'ROLLBACK_STOPPING_TARGET',
      ].includes(phase);
    const restoring =
      phase === 'ROLLBACK_RESTORING_NODES' || phase === 'ROLLBACK_STARTING_OLD';
    if (upgradeMode === 'STATEFUL_FULL_STOP') {
      if (phase === 'ROLLBACK_WAIT_BACKUP_RESTORE' || restoring)
        actions.push('rollback/restore-confirmation');
      if (canStop) actions.push('rollback/stop-confirmation');
    }
    if (upgradeMode === 'STATELESS_DIRECT' && (canStop || restoring))
      actions.push('rollback/execute');
  }
  if (attachedCommand(status) && !phase.startsWith('ROLLBACK_'))
    actions.push('reconcile');
  return actions;
}

export default function ServiceUpgradePanel(props: Props) {
  const cluster = useContext(ClusterContext);
  const { initialState } = useModel('@@initialState');
  const user = initialState?.currentUser;
  const { service } = props;
  if (
    !cluster ||
    cluster.clusterId !== service.clusterId ||
    cluster.clusterInfo.id !== service.clusterId ||
    cluster.clusterInfo.archType !== 'physical' ||
    cluster.clusterInfo.manageMode === 'IMPORTED' ||
    !canManageCluster(user, cluster.clusterInfo)
  )
    return null;
  return (
    <UpgradeControls
      key={`${service.clusterId}/${service.id}/${user?.userid ?? user?.id}`}
      {...props}
    />
  );
}

function UpgradeControls({ service, onRefresh }: Props) {
  const t = useUpgradeText();
  const { id: instanceId, clusterId } = service;
  const api = useMemo(() => serviceUpgradeApi(clusterId), [clusterId]);
  const summary = service.serviceUpgrade;
  const [status, setStatus] = useState<UpgradeStatus | null>();
  const loaded = status !== undefined;
  const [wizard, setWizard] = useState(false);
  const [open, setOpen] = useState(false);
  const [dag, setDag] = useState<{ commandId: string; dagId: string }>();
  const [reading, setReading] = useState(false);
  const { run, working, busy, alive, error, setError } = useUpgradeAction(
    t('actionFailed'),
  );
  const [loadError, setLoadError] = useState('');
  const [confirmation, setConfirmation] = useState<{
    status: UpgradeStatus;
    action: Action;
  }>();
  const action = confirmation?.action;
  const form = useUpgradeConfirmation(
    action === 'close-failed-install',
    working,
  );
  const [checks, setChecks] = useState<ReconcileResult>();
  const readPending = useRef(false);
  const epoch = useRef(0);
  const loadFailed = t('loadFailed');
  const changed = t('changed');

  const readCurrent = useCallback(async () => {
    const data = await api.current(instanceId);
    if (
      data &&
      (data.clusterId !== clusterId || data.serviceInstanceId !== instanceId)
    ) {
      throw new Error(changed);
    }
    return data ?? null;
  }, [api, changed, clusterId, instanceId]);

  const load = useCallback(async () => {
    if (busy.current || readPending.current || document.hidden) return;
    const start = epoch.current;
    const applicable = () => alive.current && start === epoch.current;
    readPending.current = true;
    setReading(true);
    try {
      const data = await readCurrent();
      if (applicable()) {
        setStatus(data);
        setLoadError('');
      }
    } catch (cause) {
      if (applicable()) setLoadError(upgradeError(cause, loadFailed));
    } finally {
      readPending.current = false;
      if (alive.current) setReading(false);
    }
  }, [loadFailed, readCurrent]);

  useEffect(() => {
    return () => {
      ++epoch.current;
    };
  }, []);

  const summaryPhase = summary?.phase;
  const summaryTime = summary?.updateTime;
  useEffect(() => {
    if ((open || summaryPhase || service.upgradeAvailable) && !wizard)
      void load();
  }, [load, open, service.upgradeAvailable, summaryPhase, summaryTime, wizard]);

  const active = status != null && !isTerminalPhase(status.phase);
  const paused = wizard || Boolean(confirmation);
  const wakeOnVisible =
    !paused && (open || active || summaryPhase || service.upgradeAvailable);
  useEffect(() => {
    if (!wakeOnVisible) return;
    document.addEventListener('visibilitychange', load);
    return () => document.removeEventListener('visibilitychange', load);
  }, [load, wakeOnVisible]);

  useEffect(() => {
    if ((!open && !active) || paused) return;
    const timer = window.setInterval(load, 5_000);
    return () => window.clearInterval(timer);
  }, [active, load, open, paused]);

  function ask(action: Action, current: UpgradeStatus) {
    if (busy.current) return;
    ++epoch.current;
    form.reset();
    setError('');
    setChecks(undefined);
    setConfirmation({ status: current, action });
  }

  function dismiss(closeDrawer = false) {
    if (busy.current) return;
    setConfirmation(undefined);
    setError('');
    if (closeDrawer) {
      setChecks(undefined);
      setOpen(false);
    }
  }

  async function refresh() {
    try {
      await onRefresh();
    } catch {
      if (alive.current) setLoadError(t('refreshFailed'));
    }
  }

  function submit() {
    if (!confirmation || !form.ready) return;
    const { status: snapshot, action } = confirmation;
    return run(async () => {
      ++epoch.current;
      const latest = await readCurrent();
      if (!alive.current) return;
      if (
        !latest ||
        latest.upgradeId !== snapshot.upgradeId ||
        latest.phase !== snapshot.phase ||
        attachedCommand(latest) !== attachedCommand(snapshot) ||
        latest.backupReference !== snapshot.backupReference ||
        !availableActions(latest).includes(action)
      ) {
        setStatus(latest);
        setConfirmation(undefined);
        throw new Error(changed);
      }
      let result: UpgradeStatus;
      if (action === 'reconcile') {
        const commandId = attachedCommand(latest);
        if (!commandId) throw new Error(changed);
        const report = await api.reconcile(latest.upgradeId, commandId);
        if (!alive.current) return;
        if (report.commandId !== commandId) throw new Error(changed);
        setChecks(report);
        result = report.attempt;
        if (!report.reconciled) setError(t('reconcileIncomplete'));
      } else {
        result = await api.action(
          latest.upgradeId,
          action,
          action === 'rollback/restore-confirmation'
            ? latest.backupReference
            : action === 'close-failed-install'
              ? {
                  cleanupConfirmed: form.confirmed.checked,
                  cleanupReason: form.detail.value.trim(),
                }
              : undefined,
        );
      }
      if (!alive.current) return;
      if (
        result.upgradeId !== latest.upgradeId ||
        result.clusterId !== clusterId ||
        result.serviceInstanceId !== instanceId
      ) {
        throw new Error(changed);
      }
      setStatus(result);
      if (action === 'acceptance-confirmation' && result.phase !== 'SUCCEEDED')
        throw new Error(changed);
      form.reset();
      setConfirmation(
        action === 'rollback/stop-confirmation' &&
          result.phase === 'ROLLBACK_WAIT_BACKUP_RESTORE'
          ? { status: result, action: 'rollback/restore-confirmation' }
          : undefined,
      );
    }, refresh);
  }

  const rollback = action?.startsWith('rollback/');
  const errorAlert = error && <Alert type="error" title={error} showIcon />;
  const canStart =
    loaded && !active && !loadError && service.upgradeAvailable && !wizard;
  const commandId = status && attachedCommand(status);
  const linkedDag = dag && dag.commandId === commandId;
  function showCommand() {
    const path = linkedDag ? `dag/${encodeURIComponent(dag.dagId)}` : 'command';
    history.push(`/cluster/${clusterId}/${path}`);
  }

  const confirmationBody = confirmation && action && (
    <div className="grid gap-3">
      {errorAlert}
      <p>{versionChange(t, confirmation.status)}</p>
      {action === 'reconcile' && (
        <p>
          {t('command', { id: attachedCommand(confirmation.status) ?? '—' })}
        </p>
      )}
      {action === 'rollback/restore-confirmation' && (
        <>
          <p>{t('restoreGuide')}</p>
          <dl className="grid gap-1">
            <dt>{t('backup')}</dt>
            <dd className="break-all">
              {confirmation.status.backupReference ?? '—'}
            </dd>
            <dt>{t('fingerprint')}</dt>
            <dd className="break-all">
              {confirmation.status.schemaFingerprint ?? '—'}
            </dd>
          </dl>
        </>
      )}
      <Checkbox {...form.ack}>
        {t(
          action === 'reconcile'
            ? 'reconcileAck'
            : action === 'acceptance-confirmation'
              ? 'acceptAck'
              : 'ack',
        )}
      </Checkbox>
      {action === 'close-failed-install' && (
        <>
          <Checkbox {...form.confirmed}>{t('cleanupConfirmed')}</Checkbox>
          <label htmlFor={form.detail.id}>
            {t('cleanupReason')}
            <Input {...form.detail} />
          </label>
        </>
      )}
    </div>
  );
  const confirm = t('confirm');
  const confirmProps = { disabled: !form.ready, 'aria-label': confirm };

  if (!service.upgradeAvailable && !summary && !status && !wizard && !open)
    return null;
  return (
    <Space wrap>
      {canStart && (
        <Button type="primary" onClick={() => setWizard(true)}>
          {t('wizard')}
        </Button>
      )}
      <Button onClick={() => setOpen(true)}>{t('progress')}</Button>
      {wizard && (
        <ServiceUpgradeWizard
          clusterId={clusterId}
          instanceId={instanceId}
          onClose={() => setWizard(false)}
          onPrepared={(attempt) => {
            ++epoch.current;
            setStatus(attempt);
          }}
          onExecuted={(result) => {
            setDag(result);
            setStatus(
              (attempt) =>
                attempt && { ...attempt, commandId: result.commandId },
            );
            setWizard(false);
            setOpen(true);
          }}
        />
      )}
      <Drawer
        open={open}
        title={t('progress')}
        onClose={() => dismiss(true)}
        {...dialogProps(working)}
      >
        <div className="grid gap-3">
          {loadError && <Alert type="warning" title={loadError} showIcon />}
          {!confirmation && errorAlert}
          {rollback && action ? (
            <>
              <h3>{t(actionLabels[action])}</h3>
              {confirmationBody}
              <Space wrap>
                <Button disabled={working} onClick={() => dismiss()}>
                  {t('back')}
                </Button>
                <Button
                  danger
                  type="primary"
                  {...confirmProps}
                  loading={working}
                  onClick={() => void submit()}
                >
                  {confirm}
                </Button>
              </Space>
            </>
          ) : (
            <>
              <Button
                className="w-fit"
                loading={reading}
                disabled={working}
                onClick={() => void load()}
              >
                {t('refresh')}
              </Button>
              {status ? (
                <>
                  <strong>
                    {t('stage', {
                      phase: upgradePhaseText(t, status.phase, 'raw'),
                    })}
                  </strong>
                  <p>{versionChange(t, status)}</p>
                  {status.lastError && (
                    <Alert type="error" title={status.lastError} showIcon />
                  )}
                  {commandId && (
                    <Space wrap>
                      <span>{t('command', { id: commandId })}</span>
                      <Button type="link" onClick={showCommand}>
                        {t(linkedDag ? 'dag' : 'commandHistory')}
                      </Button>
                    </Space>
                  )}
                  {status.recoveryCommandId && (
                    <p className="break-all">
                      {t('recoveryCommand', { id: status.recoveryCommandId })}
                    </p>
                  )}
                  <Space wrap>
                    {availableActions(status).map((item) => (
                      <Button
                        key={item}
                        disabled={working || reading || Boolean(loadError)}
                        onClick={() => ask(item, status)}
                      >
                        {t(actionLabels[item])}
                      </Button>
                    ))}
                  </Space>
                  <section>
                    <h3>{t('nodeProgress')}</h3>
                    {status.nodeProgress?.length ? (
                      <ul className="grid gap-2">
                        {status.nodeProgress.map((node) => (
                          <li
                            key={`${node.hostname}/${node.roleName}/${node.operation}`}
                            className="break-words"
                          >
                            {node.hostname}
                            {node.roleName && ` / ${node.roleName}`} ·{' '}
                            {node.operation} <Tag>{node.result}</Tag>
                          </li>
                        ))}
                      </ul>
                    ) : (
                      <p>{t('noNodeProgress')}</p>
                    )}
                  </section>
                </>
              ) : (
                <p>{t(loaded ? 'noAttempt' : 'loading')}</p>
              )}
              {checks && (
                <ul className="grid gap-2">
                  {checks.checks.map((check) => (
                    <li
                      key={`${check.operation}/${check.hostname}/${check.result}`}
                    >
                      <Tag color={check.verified ? 'success' : 'error'}>
                        {t(check.verified ? 'verified' : 'unverified')}
                      </Tag>
                      {check.hostname} {check.operation} · {check.result}
                    </li>
                  ))}
                </ul>
              )}
            </>
          )}
        </div>
      </Drawer>
      {confirmation && !rollback && (
        <Modal
          title={action && t(actionLabels[action])}
          open
          onCancel={() => dismiss()}
          onOk={() => void submit()}
          okText={confirm}
          cancelText={t('cancel')}
          okButtonProps={confirmProps}
          cancelButtonProps={{ disabled: working }}
          confirmLoading={working}
          {...dialogProps(working)}
        >
          {confirmationBody}
        </Modal>
      )}
    </Space>
  );
}
