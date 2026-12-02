import { useIntl } from '@umijs/max';
import messages from '@/locales/zh-CN/serviceUpgrade';

type Key = keyof typeof messages extends `upgrade.${infer Name}` ? Name : never;

export function useUpgradeText() {
  const intl = useIntl();
  return (key: Key, values?: Record<string, string | number>) => {
    const id = `upgrade.${key}` as const;
    return intl.formatMessage({ id, defaultMessage: messages[id] }, values);
  };
}

export function isUpgradePhase(phase: string): phase is Key {
  return Object.hasOwn(messages, `upgrade.${phase}`);
}
