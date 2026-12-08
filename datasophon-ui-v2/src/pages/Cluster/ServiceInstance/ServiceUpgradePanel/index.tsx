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
  useId,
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
import { isUpgradePhase, useUpgradeText } from '@/utils/upgradeText';
import ServiceUpgradeWizard from '../ServiceUpgradeWizard';

interface Props {
  service: DATASOPHON.ServiceInstanceInfo;
  onRefresh: () => Promise<void>;
}

const terminal = (phase?: string) =>
  ['SUCCEEDED', 'ROLLED_BACK', 'CANCELLED'].includes(phase ?? '');
const failed = (phase: string) => ['FAILED', 'INDETERMINATE'].includes(phase);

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

const ROLLBACK_RESUME_PHASES = [
  'ROLLBACK_STOPPING_TARGET',
  'ROLLBACK_RESTORING_NODES',
  'ROLLBACK_STARTING_OLD',
];

function availableActions(status: UpgradeStatus): Action[] {
  const { phase, operationKind, upgradeMode } = status;
  const actions: Action[] = [];
  if (operationKind === 'UPGRADE' && phase === 'PREPARED')
    actions.push('cancel');
  if (operationKind === 'INSTALL' && status.commandId && !terminal(phase))
    actions.push('close-failed-install');
  if (operationKind === 'UPGRADE') {
    if (phase === 'AWAITING_ACCEPTANCE')
      actions.push('acceptance-confirmation');
    if (
      upgradeMode === 'STATEFUL_FULL_STOP' &&
      (phase === 'ROLLBACK_WAIT_BACKUP_RESTORE' ||
        phase === 'ROLLBACK_RESTORING_NODES' ||
        phase === 'ROLLBACK_STARTING_OLD')
    ) {
      actions.push('rollback/restore-confirmation');
    }
    if (
      failed(phase) ||
      phase === 'AWAITING_ACCEPTANCE' ||
      phase === 'STOPPED_OPERATOR' ||
      phase === 'ROLLBACK_STOPPING_TARGET'
    ) {
      if (upgradeMode === 'STATEFUL_FULL_STOP')
        actions.push('rollback/stop-confirmation');
    }
    if (
      upgradeMode === 'STATELESS_DIRECT' &&
      (failed(phase) ||
        phase === 'AWAITING_ACCEPTANCE' ||
        phase === 'STOPPED_OPERATOR' ||
        ROLLBACK_RESUME_PHASES.includes(phase))
    ) {
      actions.push('rollback/execute');
    }
  }
  if (
    attachedCommand(status) &&
    !terminal(phase) &&
    !phase.startsWith('ROLLBACK_')
  ) {
    actions.push('reconcile');
  }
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
  const cleanupReasonId = useId();
  const { id: instanceId, clusterId } = service;
  const api = useMemo(() => serviceUpgradeApi(clusterId), [clusterId]);
  const summary = service.serviceUpgrade ?? service.dsUpgrade;
  const [status, setStatus] = useState<UpgradeStatus | null>(null);
  const [loaded, setLoaded] = useState(false);
  const [wizard, setWizard] = useState(false);
  const [open, setOpen] = useState(false);
  const [dag, setDag] = useState<{ commandId: string; dagId: string }>();
  const [reading, setReading] = useState(false);
  const [working, setWorking] = useState(false);
  const [loadError, setLoadError] = useState('');
  const [actionError, setActionError] = useState<string>();
  const [confirmation, setConfirmation] = useState<{
    status: UpgradeStatus;
    action: Action;
  }>();
  const [ack, setAck] = useState(false);
  const [cleanupConfirmed, setCleanupConfirmed] = useState(false);
  const [cleanupReason, setCleanupReason] = useState('');
  const [checks, setChecks] = useState<ReconcileResult>();
  const alive = useRef(false);
  const busy = useRef(false);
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
    return data;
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
        setLoaded(true);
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
    alive.current = true;
    return () => {
      alive.current = false;
      ++epoch.current;
    };
  }, []);

  const summaryPhase = summary?.phase;
  const summaryTime = summary?.updateTime;
  useEffect(() => {
    if ((open || summaryPhase || service.upgradeAvailable) && !wizard)
      void load();
  }, [load, open, service.upgradeAvailable, summaryPhase, summaryTime, wizard]);

  const active = status != null && !terminal(status.phase);
  useEffect(() => {
    const wake = () => {
      if (
        !document.hidden &&
        (open || active || summaryPhase || service.upgradeAvailable) &&
        !wizard &&
        !confirmation
      )
        void load();
    };
    document.addEventListener('visibilitychange', wake);
    return () => document.removeEventListener('visibilitychange', wake);
  }, [
    active,
    confirmation,
    load,
    open,
    service.upgradeAvailable,
    summaryPhase,
    wizard,
  ]);

  useEffect(() => {
    if ((!open && !active) || wizard || confirmation) return;
    const timer = window.setInterval(() => {
      void load();
    }, 5_000);
    return () => window.clearInterval(timer);
  }, [active, confirmation, load, open, wizard]);

  function ask(action: Action, current: UpgradeStatus) {
    if (busy.current) return;
    ++epoch.current;
    setAck(false);
    setCleanupConfirmed(false);
    setCleanupReason('');
    setActionError(undefined);
    setChecks(undefined);
    setConfirmation({ status: current, action });
  }

  async function submit() {
    if (
      busy.current ||
      !confirmation ||
      !ack ||
      (confirmation.action === 'close-failed-install' &&
        (!cleanupConfirmed || cleanupReason.trim().length === 0))
    )
      return;
    busy.current = true;
    ++epoch.current;
    setWorking(true);
    setActionError(undefined);
    const { status: snapshot, action } = confirmation;
    try {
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
        setAck(false);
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
        if (!report.reconciled) setActionError(t('reconcileIncomplete'));
      } else {
        result = await api.action(
          latest.upgradeId,
          action,
          action === 'rollback/restore-confirmation'
            ? latest.backupReference
            : action === 'close-failed-install'
              ? {
                  cleanupConfirmed,
                  cleanupReason: cleanupReason.trim(),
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
      setAck(false);
      setConfirmation(
        action === 'rollback/stop-confirmation' &&
          result.phase === 'ROLLBACK_WAIT_BACKUP_RESTORE'
          ? { status: result, action: 'rollback/restore-confirmation' }
          : undefined,
      );
      try {
        await onRefresh();
      } catch {
        if (alive.current) setLoadError(t('refreshFailed'));
      }
    } catch (cause) {
      if (alive.current) setActionError(upgradeError(cause, t('actionFailed')));
    } finally {
      busy.current = false;
      if (alive.current) setWorking(false);
    }
  }

  const action = confirmation?.action;
  const rollback = action?.startsWith('rollback/');
  const canStart =
    loaded && !active && !loadError && service.upgradeAvailable && !wizard;
  const commandId = status && attachedCommand(status);
  const confirmationBody = confirmation && action && (
    <div className="grid gap-3">
      {actionError && <Alert type="error" title={actionError} showIcon />}
      <p>
        {t('versionChange', {
          source: confirmation.status.sourceProgramVersion ?? '—',
          target: confirmation.status.targetProgramVersion ?? '—',
        })}
      </p>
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
      <Checkbox
        checked={ack}
        disabled={working}
        onChange={(event) => setAck(event.target.checked)}
      >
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
          <Checkbox
            checked={cleanupConfirmed}
            disabled={working}
            onChange={(event) => setCleanupConfirmed(event.target.checked)}
          >
            {t('cleanupConfirmed')}
          </Checkbox>
          <label htmlFor={cleanupReasonId}>
            {t('cleanupReason')}
            <Input
              id={cleanupReasonId}
              value={cleanupReason}
              disabled={working}
              onChange={(event) => setCleanupReason(event.target.value)}
            />
          </label>
        </>
      )}
    </div>
  );
  const cleanupReady =
    action !== 'close-failed-install' ||
    (cleanupConfirmed && cleanupReason.trim().length > 0);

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
        onClose={() => {
          if (busy.current) return;
          setConfirmation(undefined);
          setActionError(undefined);
          setChecks(undefined);
          setOpen(false);
        }}
        closable={!working}
        mask={{ closable: !working }}
      >
        <div className="grid gap-3">
          {loadError && <Alert type="warning" title={loadError} showIcon />}
          {!confirmation && actionError && (
            <Alert type="error" title={actionError} showIcon />
          )}
          {rollback && action ? (
            <>
              <h3>{t(actionLabels[action])}</h3>
              {confirmationBody}
              <Space wrap>
                <Button
                  disabled={working}
                  onClick={() => {
                    setConfirmation(undefined);
                    setActionError(undefined);
                  }}
                >
                  {t('back')}
                </Button>
                <Button
                  danger
                  type="primary"
                  aria-label={t('confirm')}
                  disabled={!ack || !cleanupReady}
                  loading={working}
                  onClick={() => void submit()}
                >
                  {t('confirm')}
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
                      phase: isUpgradePhase(status.phase)
                        ? t(status.phase)
                        : status.phase,
                    })}
                  </strong>
                  <p>
                    {t('versionChange', {
                      source: status.sourceProgramVersion ?? '—',
                      target: status.targetProgramVersion ?? '—',
                    })}
                  </p>
                  {status.lastError && (
                    <Alert type="error" title={status.lastError} showIcon />
                  )}
                  {commandId && (
                    <Space wrap>
                      <span>{t('command', { id: commandId })}</span>
                      <Button
                        type="link"
                        onClick={() =>
                          history.push(
                            dag && dag.commandId === commandId
                              ? `/cluster/${clusterId}/dag/${encodeURIComponent(dag.dagId)}`
                              : `/cluster/${clusterId}/command`,
                          )
                        }
                      >
                        {t(
                          dag?.commandId === commandId
                            ? 'dag'
                            : 'commandHistory',
                        )}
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
          onCancel={() => {
            if (busy.current) return;
            setConfirmation(undefined);
            setActionError(undefined);
          }}
          onOk={() => void submit()}
          okText={t('confirm')}
          cancelText={t('cancel')}
          okButtonProps={{
            disabled: !ack || !cleanupReady,
            'aria-label': t('confirm'),
          }}
          cancelButtonProps={{ disabled: working }}
          confirmLoading={working}
          closable={!working}
          mask={{ closable: !working }}
        >
          {confirmationBody}
        </Modal>
      )}
    </Space>
  );
}
