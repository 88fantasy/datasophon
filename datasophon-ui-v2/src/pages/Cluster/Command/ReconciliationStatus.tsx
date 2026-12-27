import { App, Badge, Button } from 'antd';
import { useState } from 'react';
import { recheckCommand } from '@/services/dag';
import { reconciliationText } from '../DagGraph/dagStatus';

export function ReconciliationStatus({
  evidence,
}: {
  evidence: DATASOPHON.Reconciliation;
}) {
  const { reason, time } = reconciliationText(evidence);
  return (
    <div>
      <Badge status="warning" text="待核查" />
      <div>{reason}</div>
      <small>最后证据时间 {time}</small>
    </div>
  );
}

export function RecheckButton({
  clusterId,
  dagId,
  refresh,
}: {
  clusterId: number;
  dagId: string;
  refresh: () => void;
}) {
  const { message } = App.useApp();
  const [busy, setBusy] = useState(false);
  const recheck = async () => {
    if (busy) return;
    setBusy(true);
    try {
      const res = await recheckCommand(clusterId, dagId);
      if (!res?.success) throw new Error();
      message.success('已提交核查请求');
      refresh();
    } catch {
      message.error('核查请求未成功，请稍后重试');
    } finally {
      setBusy(false);
    }
  };
  return (
    <Button size="small" loading={busy} onClick={recheck}>
      重新核查
    </Button>
  );
}
