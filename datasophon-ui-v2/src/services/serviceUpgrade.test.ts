import { request } from '@umijs/max';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { isUpgradePhase, UPGRADE_PHASES } from '@/utils/upgradeText';
import { serviceUpgradeApi, upgradeError } from './serviceUpgrade';

vi.mock('@umijs/max', () => ({ request: vi.fn(), useIntl: vi.fn() }));

describe('upgradeError', () => {
  it('prefers errorMessage from a non-2xx response body', () => {
    expect(
      upgradeError(
        {
          message: 'Request failed with status code 409',
          response: {
            status: 409,
            data: { errorMessage: '必须填写清理说明' },
          },
        },
        '操作失败',
      ),
    ).toBe('必须填写清理说明');
  });

  it('uses msg when the non-2xx body has no errorMessage', () => {
    expect(
      upgradeError(
        {
          message: 'Request failed with status code 500',
          response: { status: 500, data: { msg: '后端忙' } },
        },
        '操作失败',
      ),
    ).toBe('后端忙');
  });

  it('uses the localized fallback when a non-2xx body has no message', () => {
    const error = new Error('Request failed with status code 502') as Error & {
      response: { status: number; data: object };
    };
    error.response = { status: 502, data: {} };
    expect(upgradeError(error, '升级信息获取失败')).toBe('升级信息获取失败');
  });

  it('keeps a local error message', () => {
    expect(upgradeError(new Error('升级状态已变化'), '操作失败')).toBe(
      '升级状态已变化',
    );
  });
});

describe('service upgrade requests', () => {
  beforeEach(() => {
    vi.mocked(request).mockReset();
    vi.mocked(request).mockResolvedValue({ success: true, data: { upgradeId: 'u' } });
  });

  it('posts cleanup confirmation and a reason when closing a failed install', async () => {
    await serviceUpgradeApi(5).action('u', 'close-failed-install', {
      cleanupConfirmed: true,
      cleanupReason: 'isolated files removed',
    });

    expect(request).toHaveBeenCalledWith(
      '/cluster/5/service-upgrades/u/close-failed-install',
      {
        method: 'POST',
        data: {
          confirmed: true,
          cleanupConfirmed: true,
          cleanupReason: 'isolated files removed',
        },
        skipErrorHandler: true,
      },
    );
  });
});

describe('upgrade phases', () => {
  it('recognizes only the 22 explicit lifecycle phases', () => {
    expect(UPGRADE_PHASES).toHaveLength(22);
    for (const phase of UPGRADE_PHASES) expect(isUpgradePhase(phase)).toBe(true);
    expect(isUpgradePhase('badge')).toBe(false);
    expect(isUpgradePhase('NOT_A_PHASE')).toBe(false);
  });
});
