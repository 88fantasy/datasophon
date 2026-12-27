import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { App, ConfigProvider } from 'antd';
import type { ReactNode } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { getFrameServiceDdl, updateFrameServiceDdl } from '@/services/frame';
import FrameManage from './index';

vi.mock('@umijs/max', () => ({
  useIntl: () => ({ formatMessage: ({ id }: { id: string }) => id }),
  useRequest: () => ({
    data: [
      {
        id: 1,
        frameCode: 'cluster-physical',
        frameServiceList: [
          { id: 42, serviceName: 'HDFS', serviceVersion: '3.3.6' },
        ],
      },
    ],
  }),
}));

vi.mock('@/services/frame', () => ({
  listFrameServices: vi.fn(),
  getFrameServiceDdl: vi.fn(),
  updateFrameServiceDdl: vi.fn(),
}));

vi.mock('@ant-design/pro-components', () => ({
  PageContainer: ({ children }: { children: ReactNode }) => children,
  ProTable: ({
    columns,
    dataSource,
  }: {
    columns: {
      valueType?: string;
      render?: (
        text: null,
        row: DATASOPHON.FrameServiceItemResponse,
      ) => ReactNode;
    }[];
    dataSource: DATASOPHON.FrameServiceItemResponse[];
  }) =>
    columns
      .find((column) => column.valueType === 'option')
      ?.render?.(null, dataSource[0]),
}));

// 模拟 Monaco 的受控输入接口，保留真实弹窗、校验与保存流程。
vi.mock('@monaco-editor/react', () => ({
  default: ({
    language,
    value,
    onChange,
    options,
  }: {
    language: string;
    value: string;
    onChange: (value: string) => void;
    options: { ariaLabel: string; readOnly: boolean };
  }) => (
    <textarea
      aria-label={options.ariaLabel}
      data-language={language}
      value={value}
      readOnly={options.readOnly}
      onChange={(event) => onChange(event.target.value)}
    />
  ),
}));

function openDdl() {
  // happy-dom 不派发 CSS 动画结束事件，避免弹窗一直停在退出动画中。
  render(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <App>
        <FrameManage />
      </App>
    </ConfigProvider>,
  );
  fireEvent.click(screen.getByText('编辑'));
}

const saveButton = () => screen.getByRole('button', { name: /保\s*存/ });
const editor = () => screen.findByRole('textbox', { name: '服务 DDL JSON' });

describe('Frame 服务 DDL', () => {
  beforeEach(() => {
    vi.resetAllMocks();
    vi.mocked(getFrameServiceDdl).mockResolvedValue({
      data: '{"name":"HDFS"}',
    });
    vi.mocked(updateFrameServiceDdl).mockResolvedValue({ data: undefined });
  });

  it('按服务 ID 读取 JSON，原样保存编辑后的内容并关闭弹窗', async () => {
    openDdl();
    const input = await editor();
    expect(getFrameServiceDdl).toHaveBeenCalledWith(42);
    expect(screen.getByText('编辑 DDL — HDFS 3.3.6')).toBeInTheDocument();
    expect(input).toHaveAttribute('data-language', 'json');
    expect(input).toHaveValue('{"name":"HDFS"}');

    const draft = '{\n  "name": "HDFS",\n  "enabled": true\n}\n';
    fireEvent.change(input, { target: { value: draft } });
    expect(input).toHaveValue(draft);
    fireEvent.click(saveButton());
    expect(updateFrameServiceDdl).toHaveBeenCalledWith(42, draft);
    expect(await screen.findByText('DDL 已更新')).toBeInTheDocument();
    await waitFor(() => expect(input).not.toBeInTheDocument());
  });

  it('空内容可编辑，非法 JSON 不提交且保留输入', async () => {
    vi.mocked(getFrameServiceDdl).mockResolvedValueOnce({ data: '' });
    openDdl();
    const input = await editor();
    expect(input).toHaveValue('');
    fireEvent.change(input, { target: { value: '{bad' } });
    fireEvent.click(saveButton());
    expect(
      await screen.findByText('JSON 格式错误，请检查后重试'),
    ).toBeInTheDocument();
    expect(updateFrameServiceDdl).not.toHaveBeenCalled();
    expect(input).toHaveValue('{bad');
  });

  it('读取失败时禁止用空白内容覆盖原 DDL', async () => {
    vi.mocked(getFrameServiceDdl).mockRejectedValueOnce(new Error('offline'));
    openDdl();
    expect(
      await screen.findByText('DDL 加载失败，请关闭后重试'),
    ).toBeInTheDocument();
    expect(saveButton()).toBeDisabled();
    expect(screen.queryByRole('textbox')).not.toBeInTheDocument();
    expect(updateFrameServiceDdl).not.toHaveBeenCalled();
  });

  it('保存失败后保留草稿，可以重试', async () => {
    vi.mocked(updateFrameServiceDdl).mockRejectedValueOnce(
      new Error('offline'),
    );
    openDdl();
    const input = await editor();
    fireEvent.change(input, { target: { value: '{"retry":true}' } });
    fireEvent.click(saveButton());
    expect(input).toHaveAttribute('readonly');
    await waitFor(() => expect(saveButton()).toBeEnabled());
    expect(input).toHaveValue('{"retry":true}');
    fireEvent.click(saveButton());
    expect(updateFrameServiceDdl).toHaveBeenNthCalledWith(
      2,
      42,
      '{"retry":true}',
    );
    await waitFor(() => expect(input).not.toBeInTheDocument());
  });

  it('取消后重开同一服务，先前的迟到响应不覆盖新草稿', async () => {
    const first = Promise.withResolvers<{ data: string }>();
    vi.mocked(getFrameServiceDdl).mockReturnValueOnce(first.promise);
    openDdl();
    expect(saveButton()).toBeDisabled();
    fireEvent.click(screen.getByRole('button', { name: /取\s*消/ }));
    fireEvent.click(screen.getByText('编辑'));
    const input = await editor();
    fireEvent.change(input, { target: { value: '{"new":true}' } });
    await act(async () => first.resolve({ data: '{"old":true}' }));
    expect(input).toHaveValue('{"new":true}');
  });
});
