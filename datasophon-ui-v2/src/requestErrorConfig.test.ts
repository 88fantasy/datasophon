import { message, notification } from 'antd';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { errorConfig } from './requestErrorConfig';

vi.mock('antd', () => ({
  message: {
    warning: vi.fn(),
    error: vi.fn(),
  },
  notification: {
    open: vi.fn(),
  },
}));

vi.mock('@umijs/max', () => ({
  getIntl: vi.fn(() => ({
    formatMessage: vi.fn(({ defaultMessage }) => defaultMessage),
  })),
}));

describe('requestErrorConfig', () => {
  // biome-ignore lint/style/noNonNullAssertion: config handlers are always defined
  const errorThrower = errorConfig.errorConfig!.errorThrower!;
  // biome-ignore lint/style/noNonNullAssertion: config handlers are always defined
  const errorHandler = errorConfig.errorConfig!.errorHandler!;

  beforeEach(() => {
    vi.clearAllMocks();
  });

  describe('errorThrower', () => {
    it('should throw error when success is false', () => {
      const response = {
        success: false,
        data: null,
        errorCode: 400,
        errorMessage: 'Bad Request',
        showType: 2,
      };

      expect(() => {
        errorThrower(response);
      }).toThrow('Bad Request');
    });

    it('should not throw error when success is true', () => {
      const response = {
        success: true,
        data: { id: 1 },
      };

      expect(() => {
        errorThrower(response);
      }).not.toThrow();
    });

    it('should throw BizError with correct info', () => {
      const response = {
        success: false,
        data: { detail: 'more info' },
        errorCode: 403,
        errorMessage: 'Forbidden',
        showType: 3,
      };

      expect.assertions(5);
      try {
        errorThrower(response);
      } catch (error: any) {
        expect(error.name).toBe('BizError');
        expect(error.info.errorCode).toBe(403);
        expect(error.info.errorMessage).toBe('Forbidden');
        expect(error.info.showType).toBe(3);
        expect(error.info.data).toEqual({ detail: 'more info' });
      }
    });
  });

  describe('errorHandler', () => {
    it('should rethrow error when skipErrorHandler is true', () => {
      const error = new Error('Test error');
      const opts = { skipErrorHandler: true };

      expect(() => {
        errorHandler(error, opts);
      }).toThrow('Test error');
      expect(message.error).not.toHaveBeenCalled();
      expect(message.warning).not.toHaveBeenCalled();
      expect(notification.open).not.toHaveBeenCalled();
    });

    describe.each([
      true,
      false,
    ])('authentication redirects with skipErrorHandler=%s', (skipErrorHandler) => {
      it.each([
        { response: { status: 401 } },
        { name: 'BizError', info: { showType: 9 } },
      ])('redirects to login and preserves error handling semantics: %j', (details) => {
        const original = window.location;
        Object.defineProperty(window, 'location', {
          configurable: true,
          value: { href: '/ddh/cluster/1/overview' },
        });
        const error = Object.assign(new Error('expired'), details);
        try {
          const handle = () => errorHandler(error, { skipErrorHandler });
          if (skipErrorHandler) {
            expect(handle).toThrow(error);
          } else {
            expect(handle()).toBeUndefined();
          }
          expect(window.location.href).toBe('/ddh/user/login');
          expect(message.error).not.toHaveBeenCalled();
          expect(message.warning).not.toHaveBeenCalled();
          expect(notification.open).not.toHaveBeenCalled();
        } finally {
          Object.defineProperty(window, 'location', {
            configurable: true,
            value: original,
          });
        }
      });
    });

    it('should handle SILENT showType', () => {
      const error: any = new Error('Silent error');
      error.name = 'BizError';
      error.info = {
        errorCode: 1001,
        errorMessage: 'Silent error',
        showType: 0,
      };

      errorHandler(error, {});

      expect(message.warning).not.toHaveBeenCalled();
      expect(message.error).not.toHaveBeenCalled();
      expect(notification.open).not.toHaveBeenCalled();
    });

    it('should handle WARN_MESSAGE showType', () => {
      const error: any = new Error('Warning');
      error.name = 'BizError';
      error.info = {
        errorCode: 1002,
        errorMessage: 'This is a warning',
        showType: 1,
      };

      errorHandler(error, {});

      expect(message.warning).toHaveBeenCalledWith('This is a warning');
    });

    it('should handle ERROR_MESSAGE showType', () => {
      const error: any = new Error('Error message');
      error.name = 'BizError';
      error.info = {
        errorCode: 1003,
        errorMessage: 'This is an error',
        showType: 2,
      };

      errorHandler(error, {});

      expect(message.error).toHaveBeenCalledWith('This is an error');
    });

    it('should handle NOTIFICATION showType', () => {
      const error: any = new Error('Notification');
      error.name = 'BizError';
      error.info = {
        errorCode: 1004,
        errorMessage: 'This is a notification',
        showType: 3,
      };

      errorHandler(error, {});

      expect(notification.open).toHaveBeenCalledWith({
        title: 1004,
        description: 'This is a notification',
      });
    });

    it('should handle default case for unknown showType', () => {
      const error: any = new Error('Unknown type');
      error.name = 'BizError';
      error.info = {
        errorCode: 1005,
        errorMessage: 'Unknown error type',
        showType: 99,
      };

      errorHandler(error, {});

      expect(message.error).toHaveBeenCalledWith('Unknown error type');
    });

    it('should handle axios response error', () => {
      const error: any = new Error('Axios error');
      error.response = {
        status: 500,
        data: {},
      };

      errorHandler(error, {});

      expect(message.error).toHaveBeenCalledWith('Response status:500');
    });

    it('shows the server errorMessage for a non-2xx response', () => {
      const error = Object.assign(
        new Error('Request failed with status code 403'),
        {
          response: {
            status: 403,
            data: {
              success: false,
              errorMessage: '当前用户没有操作权限',
            },
          },
        },
      );

      errorHandler(error, {});

      expect(message.error).toHaveBeenCalledExactlyOnceWith(
        '当前用户没有操作权限',
      );
    });

    it('preserves page-owned handling for a non-2xx response', () => {
      const error = Object.assign(
        new Error('Request failed with status code 403'),
        {
          response: {
            status: 403,
            data: { errorMessage: '当前用户没有操作权限' },
          },
        },
      );

      expect(() => errorHandler(error, { skipErrorHandler: true })).toThrow(
        error,
      );
      expect(message.error).not.toHaveBeenCalled();
    });

    it.each([
      [{ msg: '参数不合法' }, '参数不合法'],
      [{ errorMessage: '  没有权限  ', msg: '旧消息' }, '没有权限'],
      [{ errorMessage: ' ', msg: '  参数不合法  ' }, '参数不合法'],
      [
        Object.assign(Object.create(null), { errorMessage: '没有权限' }),
        '没有权限',
      ],
    ])('uses only a nonempty server errorMessage or msg: %j', (data, expected) => {
      const error = Object.assign(new Error('HTTP 403'), {
        response: { status: 403, data },
      });
      errorHandler(error, {});

      expect(message.error).toHaveBeenCalledExactlyOnceWith(expected);
    });

    it.each([
      '   ',
      null,
      123,
    ])('falls back when errorMessage is not a nonempty string: %j', (errorMessage) => {
      const error = Object.assign(new Error('HTTP 403'), {
        response: { status: 403, data: { errorMessage } },
      });
      errorHandler(error, {});

      expect(message.error).toHaveBeenCalledExactlyOnceWith(
        'Response status:403',
      );
    });

    it.each([
      '<html>502 Bad Gateway</html>',
      null,
      undefined,
      [],
      123,
      false,
      Object.assign([], { errorMessage: 'array message' }),
      Object.assign(new Blob(['html']), { errorMessage: 'binary message' }),
      Object.assign(new ArrayBuffer(8), { msg: 'buffer message' }),
      Object.assign(new Date(0), { errorMessage: 'class instance message' }),
      { message: 'Spring default English message' },
    ])('does not interpret non-JSON-object response bodies as messages: %j', (data) => {
      const error = Object.assign(new Error('HTTP 502'), {
        response: { status: 502, data },
      });
      errorHandler(error, {});

      expect(message.error).toHaveBeenCalledExactlyOnceWith(
        'Response status:502',
      );
    });

    it.each([
      true,
      false,
    ])('redirects HTTP 401 with a server message before showing errors, skip=%s', (skipErrorHandler) => {
      const original = window.location;
      Object.defineProperty(window, 'location', {
        configurable: true,
        value: { href: '/ddh/cluster/3/service/32' },
      });
      const error = Object.assign(new Error('expired'), {
        response: { status: 401, data: { errorMessage: '登录已过期' } },
      });
      try {
        const handle = () => errorHandler(error, { skipErrorHandler });
        if (skipErrorHandler) expect(handle).toThrow(error);
        else expect(handle()).toBeUndefined();
        expect(window.location.href).toBe('/ddh/user/login');
        expect(message.error).not.toHaveBeenCalled();
      } finally {
        Object.defineProperty(window, 'location', {
          configurable: true,
          value: original,
        });
      }
    });

    it('should handle offline error', () => {
      const error: any = new Error('Network error');
      error.request = {};

      const originalOnLine = navigator.onLine;
      Object.defineProperty(navigator, 'onLine', {
        writable: true,
        value: false,
      });

      try {
        errorHandler(error, {});

        expect(message.error).toHaveBeenCalledWith(
          'Network unavailable. Please check your connection and try again.',
        );
      } finally {
        Object.defineProperty(navigator, 'onLine', {
          writable: true,
          value: originalOnLine,
        });
      }
    });

    it('should handle request error with no response', () => {
      const error: any = new Error('Request error');
      error.request = {};

      errorHandler(error, {});

      expect(message.error).toHaveBeenCalledWith(
        'None response! Please retry.',
      );
    });

    it('should handle generic error', () => {
      const error: any = new Error('Generic error');

      errorHandler(error, {});

      expect(message.error).toHaveBeenCalledWith(
        'Request error, please retry.',
      );
    });
  });

  describe('requestInterceptors (CSRF)', () => {
    const interceptor = errorConfig.requestInterceptors?.[0] as (config: {
      url?: string;
      method?: string;
      headers?: Record<string, string>;
    }) => { headers?: Record<string, string> };

    // 用 spy 控制 document.cookie 读取，避免 jsdom cookie 在用例间泄漏
    function mockCookie(value: string) {
      vi.spyOn(document, 'cookie', 'get').mockReturnValue(value);
    }

    afterEach(() => vi.restoreAllMocks());

    it('GET 请求不注入 CSRF header', () => {
      mockCookie('XSRF-TOKEN=test-token');
      const config = { method: 'GET', headers: {} };
      const result = interceptor(config);
      expect(result.headers?.['X-XSRF-TOKEN']).toBeUndefined();
    });

    it('POST 请求有 cookie 时注入 X-XSRF-TOKEN', () => {
      mockCookie('XSRF-TOKEN=abc123');
      const config = { method: 'POST', headers: {} };
      const result = interceptor(config);
      expect(result.headers?.['X-XSRF-TOKEN']).toBe('abc123');
    });

    it('POST 请求无 cookie 时不注入空 header', () => {
      mockCookie('');
      const config = { method: 'POST', headers: {} };
      const result = interceptor(config);
      expect(result.headers?.['X-XSRF-TOKEN']).toBeUndefined();
    });

    it('无 method 时默认当 GET 处理，不注入', () => {
      mockCookie('XSRF-TOKEN=abc123');
      const config = { headers: {} };
      const result = interceptor(config);
      expect(result.headers?.['X-XSRF-TOKEN']).toBeUndefined();
    });
  });
});
