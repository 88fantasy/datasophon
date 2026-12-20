import { Alert, Button, Checkbox, Input, Modal, Tag } from 'antd';
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import {
  type ConfigPreview,
  serviceUpgradeApi,
  type UpgradeCandidate,
  type UpgradeExecution,
  type UpgradeStatus,
  upgradeError,
} from '@/services/serviceUpgrade';
import { useUpgradeText } from '@/utils/upgradeText';

interface Props {
  clusterId: number;
  instanceId: number;
  onClose: () => void;
  onPrepared: (status: UpgradeStatus) => void;
  onExecuted: (result: UpgradeExecution) => void;
}

const show = (value: unknown) =>
  value == null
    ? '—'
    : typeof value === 'string'
      ? value
      : JSON.stringify(value);

export default function ServiceUpgradeWizard({
  clusterId,
  instanceId,
  onClose,
  onPrepared,
  onExecuted,
}: Props) {
  const t = useUpgradeText();
  const loadFailed = t('loadFailed');
  const api = useMemo(() => serviceUpgradeApi(clusterId), [clusterId]);
  const [candidates, setCandidates] =
    useState<Awaited<ReturnType<typeof api.candidates>>>();
  const [target, setTarget] = useState<UpgradeCandidate>();
  const [preview, setPreview] = useState<ConfigPreview>();
  const [step, setStep] = useState(0);
  const [overrides, setOverrides] = useState<Record<string, unknown>>({});
  const [numericDrafts, setNumericDrafts] = useState<Record<string, string>>(
    {},
  );
  const [drained, setDrained] = useState(false);
  const backupInput = useId();
  const [backup, setBackup] = useState('');
  const [recoverable, setRecoverable] = useState(false);
  const [prepared, setPrepared] = useState<UpgradeStatus>();
  const [working, setWorking] = useState(false);
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  const busy = useRef(false);
  const live = useRef(false);

  useEffect(() => {
    live.current = true;
    let cancelled = false;
    void api
      .candidates(instanceId)
      .then((data) => {
        if (!cancelled) setCandidates(data);
      })
      .catch((cause: unknown) => {
        if (!cancelled) setError(upgradeError(cause, loadFailed));
      });
    return () => {
      cancelled = true;
      live.current = false;
    };
  }, [api, instanceId, loadFailed, revision]);

  const needsBackup =
    target?.requiresBackup || target?.upgradeMode === 'STATEFUL_FULL_STOP';
  async function next() {
    if (busy.current || !target) return;
    if (step === 1) {
      setStep(2);
      return;
    }
    busy.current = true;
    setWorking(true);
    setError('');
    try {
      const data = await api.preview(instanceId, target.frameServiceId);
      if (!live.current) return;
      setPreview(data);
      setOverrides({});
      setNumericDrafts({});
      setStep(1);
    } catch (cause) {
      if (live.current) setError(upgradeError(cause, loadFailed));
    } finally {
      busy.current = false;
      if (live.current) setWorking(false);
    }
  }

  async function execute() {
    if (
      busy.current ||
      !target ||
      !drained ||
      (needsBackup && (!backup.trim() || !recoverable))
    )
      return;
    busy.current = true;
    setWorking(true);
    setError('');
    try {
      const attempt =
        prepared ??
        (await api.prepare({
          serviceInstanceId: instanceId,
          targetFrameServiceId: target.frameServiceId,
          schedulingDrained: true,
          ...(needsBackup
            ? {
                backupReference: backup.trim(),
                backupRecoverabilityConfirmed: true,
              }
            : {}),
          configOverrides: overrides,
        }));
      if (!live.current) return;
      if (
        attempt.clusterId !== clusterId ||
        attempt.serviceInstanceId !== instanceId ||
        attempt.phase !== 'PREPARED'
      ) {
        throw new Error(t('changed'));
      }
      setPrepared(attempt);
      onPrepared(attempt);
      const result = await api.execute(attempt.upgradeId);
      if (!live.current) return;
      if (
        result.upgradeId !== attempt.upgradeId ||
        result.serviceInstanceId !== instanceId ||
        !result.dagId ||
        !result.commandId
      ) {
        throw new Error(t('changed'));
      }
      onExecuted(result);
    } catch (cause) {
      if (live.current) setError(upgradeError(cause, t('actionFailed')));
    } finally {
      busy.current = false;
      if (live.current) setWorking(false);
    }
  }

  const sections =
    preview && (['preserved', 'added', 'removed', 'changedDefaults'] as const);
  return (
    <Modal
      open
      title={t('wizard')}
      onCancel={() => {
        if (!busy.current) onClose();
      }}
      closable={!working}
      mask={{ closable: !working }}
      footer={[
        <Button key="close" disabled={working} onClick={onClose}>
          {t('close')}
        </Button>,
        ...(step > 0 && !prepared
          ? [
              <Button
                key="back"
                disabled={working}
                onClick={() => {
                  setError('');
                  setStep(step - 1);
                }}
              >
                {t('back')}
              </Button>,
            ]
          : []),
        <Button
          key="continue"
          aria-label={t(step === 2 ? 'start' : 'next')}
          type="primary"
          loading={working}
          disabled={
            !target ||
            (step === 2 &&
              (!drained ||
                Boolean(needsBackup && (!backup.trim() || !recoverable))))
          }
          onClick={() => void (step === 2 ? execute() : next())}
        >
          {t(step === 2 ? 'start' : 'next')}
        </Button>,
      ]}
    >
      {error && <Alert className="mb-3" type="error" showIcon title={error} />}
      <h3>{t(step === 0 ? 'versions' : step === 1 ? 'preview' : 'checks')}</h3>
      {step === 0 &&
        (candidates ? (
          <fieldset className="grid gap-2">
            <legend>
              {t('current', { version: candidates.currentVersion })}
            </legend>
            {!candidates.candidates.length && <p>{t('noCandidates')}</p>}
            {candidates.candidates.map((item) => (
              <label
                className="flex flex-wrap items-center gap-2"
                key={item.frameServiceId}
              >
                <input
                  type="radio"
                  name="upgrade-target"
                  disabled={!item.compatible || working}
                  checked={target?.frameServiceId === item.frameServiceId}
                  onChange={() => {
                    if (target?.frameServiceId !== item.frameServiceId) {
                      setDrained(false);
                      setBackup('');
                      setRecoverable(false);
                    }
                    setTarget(item);
                  }}
                />
                <strong>v{item.version}</strong>
                <Tag>
                  {item.upgradeMode === 'STATEFUL_FULL_STOP'
                    ? t('stateful')
                    : item.upgradeMode === 'STATELESS_DIRECT'
                      ? t('stateless')
                      : item.upgradeMode === 'ROLLING_STATEFUL'
                        ? t('rolling')
                        : item.upgradeMode}
                </Tag>
                <span>
                  {item.compatible
                    ? t('compatible')
                    : item.incompatibleReason || t('incompatible')}
                </span>
              </label>
            ))}
          </fieldset>
        ) : error ? (
          <Button
            onClick={() => {
              setError('');
              setRevision(revision + 1);
            }}
          >
            {t('retry')}
          </Button>
        ) : (
          <p>{t('loading')}</p>
        ))}
      {step === 1 &&
        sections &&
        sections.map((section) => (
          <section className="mb-3" key={section}>
            <h4>{t(section)}</h4>
            <ul className="max-h-48 overflow-auto">
              {preview[section]
                .filter(({ name }) => {
                  const parameter = preview.mergedParameters.find(
                    (item) => item.name === name,
                  );
                  return !parameter?.hidden;
                })
                .map((item) => {
                  const parameter = preview.mergedParameters.find(
                    ({ name }) => name === item.name,
                  );
                  const value = item.mergedValue ?? item.targetDefaultValue;
                  const sensitive =
                    item.sensitive || parameter?.type === 'password';
                  const editable =
                    section === 'added' &&
                    parameter &&
                    !sensitive &&
                    (value == null ||
                      ['string', 'number', 'boolean'].includes(typeof value));
                  return (
                    <li className="mb-1" key={item.name}>
                      <strong>{item.label ?? item.name}</strong>{' '}
                      {section !== 'removed' && !sensitive && (
                        <span>
                          {section === 'changedDefaults' ? (
                            <>
                              <span>
                                {t('retainedCurrent', {
                                  value: show(item.currentValue),
                                })}
                              </span>{' '}
                              <span>
                                {t('targetDefault', {
                                  value: show(item.targetDefaultValue),
                                })}
                              </span>
                            </>
                          ) : section === 'added' ? (
                            show(value)
                          ) : (
                            `${show(item.currentValue)} → ${show(value)}`
                          )}
                        </span>
                      )}
                      {editable && typeof value === 'boolean' && (
                        <Checkbox
                          aria-label={t('override', { name: item.name })}
                          checked={Boolean(overrides[item.name] ?? value)}
                          disabled={working}
                          onChange={(event) =>
                            setOverrides((old) => ({
                              ...old,
                              [item.name]: event.target.checked,
                            }))
                          }
                        />
                      )}
                      {editable && typeof value !== 'boolean' && (
                        <Input
                          aria-label={t('override', { name: item.name })}
                          type={typeof value === 'number' ? 'number' : 'text'}
                          disabled={working}
                          value={
                            typeof value === 'number'
                              ? (numericDrafts[item.name] ??
                                String(overrides[item.name] ?? value ?? ''))
                              : String(overrides[item.name] ?? value ?? '')
                          }
                          onChange={(event) => {
                            const input = event.target.value;
                            if (typeof value === 'number') {
                              setNumericDrafts((old) => ({
                                ...old,
                                [item.name]: input,
                              }));
                              setOverrides((old) => {
                                const next = { ...old };
                                const trimmed = input.trim();
                                if (
                                  trimmed !== '' &&
                                  Number.isFinite(Number(trimmed))
                                )
                                  next[item.name] = Number(trimmed);
                                else delete next[item.name];
                                return next;
                              });
                              return;
                            }
                            setOverrides((old) => ({
                              ...old,
                              [item.name]: input,
                            }));
                          }}
                        />
                      )}
                    </li>
                  );
                })}
            </ul>
          </section>
        ))}
      {step === 2 && (
        <div className="grid gap-3">
          <Checkbox
            checked={drained}
            disabled={working || Boolean(prepared)}
            onChange={(e) => setDrained(e.target.checked)}
          >
            {t(needsBackup ? 'drained' : 'window')}
          </Checkbox>
          {needsBackup && (
            <>
              <label htmlFor={backupInput}>
                {t('backup')}
                <Input
                  id={backupInput}
                  value={backup}
                  disabled={working || Boolean(prepared)}
                  onChange={(e) => setBackup(e.target.value)}
                />
              </label>
              <Checkbox
                checked={recoverable}
                disabled={working || Boolean(prepared)}
                onChange={(e) => setRecoverable(e.target.checked)}
              >
                {t('recoverable')}
              </Checkbox>
            </>
          )}
        </div>
      )}
    </Modal>
  );
}
