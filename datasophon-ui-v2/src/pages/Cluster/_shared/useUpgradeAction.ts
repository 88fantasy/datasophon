import { useEffect, useRef, useState } from 'react';
import { upgradeError } from '@/services/serviceUpgrade';

export function useUpgradeAction(
  fallback: string,
  notifyError?: (text: string) => void,
) {
  const [working, setWorking] = useState(false);
  const [error, setError] = useState('');
  const busy = useRef(false);
  const alive = useRef(false);

  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
    };
  }, []);

  async function run<T>(
    request: () => Promise<T>,
    onSuccess?: (result: T) => void | Promise<void>,
    failure = fallback,
  ) {
    // A second click can arrive before React renders the loading button.
    if (busy.current) return;
    busy.current = true;
    setWorking(true);
    setError('');
    try {
      const result = await request();
      if (alive.current && onSuccess) await onSuccess(result);
    } catch (cause) {
      if (notifyError || alive.current)
        (notifyError ?? setError)(upgradeError(cause, failure));
    } finally {
      busy.current = false;
      if (alive.current) setWorking(false);
    }
  }

  return { run, working, busy, alive, error, setError };
}
