import type { CheckboxChangeEvent } from 'antd';
import { type ChangeEvent, useId, useState } from 'react';

const empty = { ack: false, confirmed: false, detail: '' };

// Both backup and cleanup require a second acknowledgement and non-blank evidence.
export function useUpgradeConfirmation(
  requiresEvidence: boolean,
  disabled: boolean,
) {
  const [form, setForm] = useState(empty);
  const id = useId();
  const checkbox = (key: 'ack' | 'confirmed') => ({
    checked: form[key],
    disabled,
    onChange: ({ target: { checked } }: CheckboxChangeEvent) =>
      setForm((old) => ({ ...old, [key]: checked })),
  });
  return {
    ready:
      form.ack &&
      (!requiresEvidence || (form.confirmed && form.detail.trim() !== '')),
    reset: () => setForm(empty),
    ack: checkbox('ack'),
    confirmed: checkbox('confirmed'),
    detail: {
      id,
      disabled,
      value: form.detail,
      onChange: ({ target: { value } }: ChangeEvent<HTMLInputElement>) =>
        setForm((old) => ({ ...old, detail: value })),
    },
  };
}

export const dialogProps = (working: boolean) => ({
  closable: !working,
  mask: { closable: !working },
});
