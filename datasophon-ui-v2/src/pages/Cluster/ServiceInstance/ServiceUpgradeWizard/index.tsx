import { Alert, Button, Checkbox, Input, Modal, Tag } from 'antd';
import { useEffect, useMemo, useState } from 'react';
import {
  type ConfigPreview,
  serviceUpgradeApi,
  type UpgradeCandidate,
  type UpgradeExecution,
  type UpgradeStatus,
  upgradeError,
} from '@/services/serviceUpgrade';
import { upgradeModeText, useUpgradeText } from '@/utils/upgradeText';
import { useUpgradeAction } from '../../_shared/useUpgradeAction';
import { dialogProps, useUpgradeConfirmation } from '../useUpgradeConfirmation';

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
  const [step, setStep] = useState<'versions' | 'preview' | 'checks'>(
    'versions',
  );
  const [overrides, setOverrides] = useState<Record<string, unknown>>({});
  const [numericDrafts, setNumericDrafts] = useState<Record<string, string>>(
    {},
  );
  const [prepared, setPrepared] = useState<UpgradeStatus>();
  const [revision, setRevision] = useState(0);
  const { run, working, busy, alive, error, setError } = useUpgradeAction(
    t('actionFailed'),
  );
  const needsBackup = Boolean(
    target?.requiresBackup || target?.upgradeMode === 'STATEFUL_FULL_STOP',
  );
  const form = useUpgradeConfirmation(
    needsBackup,
    working || Boolean(prepared),
  );
  const canContinue = target && (step !== 'checks' || form.ready);
  const buttonText = t(step === 'checks' ? 'start' : 'next');

  useEffect(() => {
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
    };
  }, [api, instanceId, loadFailed, revision]);

  function advance() {
    if (busy.current || !canContinue) return;
    if (step === 'versions') {
      return run(
        () => api.preview(instanceId, target.frameServiceId),
        (data) => {
          setPreview(data);
          setOverrides({});
          setNumericDrafts({});
          setStep('preview');
        },
        loadFailed,
      );
    }
    if (step === 'preview') {
      setStep('checks');
      return;
    }
    return run(async () => {
      const attempt =
        prepared ??
        (await api.prepare({
          serviceInstanceId: instanceId,
          targetFrameServiceId: target.frameServiceId,
          schedulingDrained: true,
          ...(needsBackup
            ? {
                backupReference: form.detail.value.trim(),
                backupRecoverabilityConfirmed: true,
              }
            : {}),
          configOverrides: overrides,
        }));
      if (!alive.current) return;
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
      if (!alive.current) return;
      if (
        result.upgradeId !== attempt.upgradeId ||
        result.serviceInstanceId !== instanceId ||
        !result.dagId ||
        !result.commandId
      ) {
        throw new Error(t('changed'));
      }
      onExecuted(result);
    });
  }

  function updateOverride(
    name: string,
    value: string | boolean,
    numeric = false,
  ) {
    if (!numeric || typeof value !== 'string') {
      setOverrides((old) => ({ ...old, [name]: value }));
      return;
    }
    setNumericDrafts((old) => ({ ...old, [name]: value }));
    setOverrides((old) => {
      const next = { ...old };
      if (value.trim() && Number.isFinite(Number(value)))
        next[name] = Number(value);
      else delete next[name];
      return next;
    });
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
      {...dialogProps(working)}
      footer={[
        <Button key="close" disabled={working} onClick={onClose}>
          {t('close')}
        </Button>,
        step !== 'versions' && !prepared && (
          <Button
            key="back"
            disabled={working}
            onClick={() => {
              setError('');
              setStep(step === 'preview' ? 'versions' : 'preview');
            }}
          >
            {t('back')}
          </Button>
        ),
        <Button
          key="continue"
          aria-label={buttonText}
          type="primary"
          loading={working}
          disabled={!canContinue}
          onClick={() => void advance()}
        >
          {buttonText}
        </Button>,
      ]}
    >
      {error && <Alert className="mb-3" type="error" showIcon title={error} />}
      <h3>{t(step)}</h3>
      {step === 'versions' &&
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
                    if (target?.frameServiceId !== item.frameServiceId)
                      form.reset();
                    setTarget(item);
                  }}
                />
                <strong>v{item.version}</strong>
                <Tag>{upgradeModeText(t, item.upgradeMode)}</Tag>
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
      {step === 'preview' &&
        sections &&
        sections.map((section) => (
          <section className="mb-3" key={section}>
            <h4>{t(section)}</h4>
            <ul className="max-h-48 overflow-auto">
              {preview[section].map((item) => {
                const { name, currentValue, targetDefaultValue } = item;
                const parameter = preview.mergedParameters.find(
                  (field) => field.name === name,
                );
                if (parameter?.hidden) return null;
                const value = item.mergedValue ?? targetDefaultValue;
                const sensitive =
                  item.sensitive || parameter?.type === 'password';
                const editable =
                  section === 'added' &&
                  parameter &&
                  !sensitive &&
                  (value == null ||
                    ['string', 'number', 'boolean'].includes(typeof value));
                const numeric = typeof value === 'number';
                return (
                  <li className="mb-1" key={name}>
                    <strong>{item.label ?? name}</strong>{' '}
                    {section !== 'removed' && !sensitive && (
                      <span>
                        {section === 'changedDefaults' ? (
                          <>
                            <span>
                              {t('retainedCurrent', {
                                value: show(currentValue),
                              })}
                            </span>{' '}
                            <span>
                              {t('targetDefault', {
                                value: show(targetDefaultValue),
                              })}
                            </span>
                          </>
                        ) : section === 'added' ? (
                          show(value)
                        ) : (
                          `${show(currentValue)} → ${show(value)}`
                        )}
                      </span>
                    )}
                    {editable &&
                      (typeof value === 'boolean' ? (
                        <Checkbox
                          aria-label={t('override', { name })}
                          checked={Boolean(overrides[name] ?? value)}
                          disabled={working}
                          onChange={(event) =>
                            updateOverride(name, event.target.checked)
                          }
                        />
                      ) : (
                        <Input
                          aria-label={t('override', { name })}
                          type={numeric ? 'number' : 'text'}
                          disabled={working}
                          value={
                            (numeric ? numericDrafts[name] : undefined) ??
                            String(overrides[name] ?? value ?? '')
                          }
                          onChange={(event) =>
                            updateOverride(name, event.target.value, numeric)
                          }
                        />
                      ))}
                  </li>
                );
              })}
            </ul>
          </section>
        ))}
      {step === 'checks' && (
        <div className="grid gap-3">
          <Checkbox {...form.ack}>
            {t(needsBackup ? 'drained' : 'window')}
          </Checkbox>
          {needsBackup && (
            <>
              <label htmlFor={form.detail.id}>
                {t('backup')}
                <Input {...form.detail} />
              </label>
              <Checkbox {...form.confirmed}>{t('recoverable')}</Checkbox>
            </>
          )}
        </div>
      )}
    </Modal>
  );
}
