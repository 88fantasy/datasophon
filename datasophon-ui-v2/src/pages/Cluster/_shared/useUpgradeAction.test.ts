import { act, renderHook } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import { useUpgradeAction } from './useUpgradeAction';

vi.mock('@umijs/max', () => ({ request: vi.fn() }));

it('rejects a second click immediately and stays busy through the refresh', async () => {
  const { result } = renderHook(() => useUpgradeAction('失败'));
  const request = vi.fn(async () => 'accepted');
  const refresh = Promise.withResolvers<void>();
  const apply = vi.fn(() => refresh.promise);
  let pending!: Promise<void>;
  await act(async () => {
    pending = result.current.run(request, apply);
    await result.current.run(request, apply);
  });
  expect(apply).toHaveBeenCalledExactlyOnceWith('accepted');
  expect(result.current.working).toBe(true);
  await act(() => result.current.run(request, apply));
  expect(request).toHaveBeenCalledTimes(1);
  await act(async () => {
    refresh.resolve();
    await pending;
  });
  expect(result.current.working).toBe(false);
});

it('does not refresh the next service when a pending action completes after unmount', async () => {
  const { result, unmount } = renderHook(() => useUpgradeAction('失败'));
  const request = Promise.withResolvers<void>();
  const refresh = vi.fn();
  let pending!: Promise<void>;
  act(() => {
    pending = result.current.run(() => request.promise, refresh);
  });
  unmount();
  request.resolve();
  await pending;
  expect(refresh).not.toHaveBeenCalled();
});

it('routes a failed sync to the toast and releases the guard for a retry', async () => {
  const toast = vi.fn();
  const { result } = renderHook(() => useUpgradeAction('同步失败', toast));
  const request = vi
    .fn()
    .mockRejectedValueOnce({
      response: { status: 409, data: { msg: '仓库忙' } },
    })
    .mockResolvedValueOnce('ok');
  const refresh = vi.fn();
  await act(() => result.current.run(request, refresh));
  expect(toast).toHaveBeenCalledExactlyOnceWith('仓库忙');
  expect(result.current.error).toBe('');
  expect(refresh).not.toHaveBeenCalled();
  await act(() => result.current.run(request, refresh));
  expect(refresh).toHaveBeenCalledExactlyOnceWith('ok');
});
