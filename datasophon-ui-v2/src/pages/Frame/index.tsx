import type { ProColumns } from '@ant-design/pro-components';
import { PageContainer, ProTable } from '@ant-design/pro-components';
import Editor from '@monaco-editor/react';
import { useIntl, useRequest } from '@umijs/max';
import { App, Empty, Modal, Popconfirm, Space, Spin, Tabs } from 'antd';
import React, { useState } from 'react';
import {
  deleteFrameK8sService,
  deleteFrameService,
  getFrameServiceDdl,
  listFrameServices,
  updateFrameServiceDdl,
} from '@/services/frame';

interface DdlModalState {
  status: 'closed' | 'loading' | 'ready' | 'saving' | 'error';
  serviceId: number | null;
  serviceName: string;
  content: string;
}

const INITIAL_DDL_MODAL: DdlModalState = {
  status: 'closed',
  serviceId: null,
  serviceName: '',
  content: '',
};

const FrameManage: React.FC = () => {
  const { message } = App.useApp();
  const intl = useIntl();
  const {
    data: frames = [],
    refresh,
    loading,
  } = useRequest(listFrameServices, {
    formatResult: (res: any) =>
      (res?.data ?? []) as DATASOPHON.FrameWithServicesResponse[],
  });
  const [ddlModal, setDdlModal] = useState<DdlModalState>(INITIAL_DDL_MODAL);

  // ── DDL 编辑 ──────────────────────────────────────────────────────────

  const handleOpenDdl = async (record: DATASOPHON.FrameServiceItemResponse) => {
    const pending: DdlModalState = {
      status: 'loading',
      serviceId: record.id,
      serviceName: [record.serviceName, record.serviceVersion]
        .filter(Boolean)
        .join(' '),
      content: '',
    };
    setDdlModal(pending);
    // 弹窗关闭或重新打开后，旧请求不能覆盖新一轮编辑。
    try {
      const result = await getFrameServiceDdl(record.id);
      setDdlModal((prev) =>
        prev === pending
          ? { ...prev, status: 'ready', content: result?.data ?? '' }
          : prev,
      );
    } catch {
      setDdlModal((prev) =>
        prev === pending ? { ...prev, status: 'error' } : prev,
      );
    }
  };

  const handleSaveDdl = async () => {
    if (!ddlModal.serviceId || ddlModal.status !== 'ready') return;
    try {
      JSON.parse(ddlModal.content);
    } catch {
      message.error('JSON 格式错误，请检查后重试');
      return;
    }
    const pending: DdlModalState = { ...ddlModal, status: 'saving' };
    setDdlModal(pending);
    try {
      await updateFrameServiceDdl(ddlModal.serviceId, ddlModal.content);
      message.success('DDL 已更新');
      setDdlModal((prev) => (prev === pending ? INITIAL_DDL_MODAL : prev));
    } catch {
      setDdlModal((prev) => (prev === pending ? ddlModal : prev));
    }
  };

  // ── 列定义 ────────────────────────────────────────────────────────────

  const physicalColumns: ProColumns<DATASOPHON.FrameServiceItemResponse>[] = [
    { dataIndex: 'index', title: '序号', valueType: 'indexBorder', width: 48 },
    { title: '服务', dataIndex: 'serviceName', ellipsis: true },
    { title: '版本', dataIndex: 'serviceVersion', ellipsis: true, width: 120 },
    {
      title: intl.formatMessage({ id: 'pages.frame.metaPath' }),
      dataIndex: 'metaPath',
      ellipsis: true,
      render: (_, row) =>
        row.metaPath || intl.formatMessage({ id: 'pages.frame.flatMetaPath' }),
    },
    { title: '描述', dataIndex: 'serviceDesc', ellipsis: true },
    {
      title: '操作',
      valueType: 'option',
      width: 140,
      render: (_, record) => (
        <Space>
          <Popconfirm
            title={intl.formatMessage(
              { id: 'pages.frame.deletePhysicalVersion' },
              {
                service: record.serviceName,
                version: record.serviceVersion ?? '',
              },
            )}
            onConfirm={async () => {
              await deleteFrameService(record.id);
              message.success('删除成功');
              refresh();
            }}
          >
            <a>删除</a>
          </Popconfirm>
          <a onClick={() => handleOpenDdl(record)}>编辑</a>
        </Space>
      ),
    },
  ];

  const k8sColumns: ProColumns<DATASOPHON.FrameK8sServiceItemResponse>[] = [
    { dataIndex: 'index', title: '序号', valueType: 'indexBorder', width: 48 },
    { title: '服务', dataIndex: 'serviceName', ellipsis: true },
    { title: '版本', dataIndex: 'serviceVersion', ellipsis: true, width: 120 },
    { title: '描述', dataIndex: 'serviceDesc', ellipsis: true },
    {
      title: '支持的制品类型',
      dataIndex: 'supportArtifacts',
      ellipsis: true,
      render: (_, record) =>
        Array.isArray(record.supportArtifacts)
          ? record.supportArtifacts.join(', ')
          : '-',
    },
    {
      title: '操作',
      valueType: 'option',
      width: 80,
      render: (_, record) => (
        <Popconfirm
          title={`确认删除服务「${record.serviceName}」?`}
          onConfirm={async () => {
            await deleteFrameK8sService(record.id);
            message.success('删除成功');
            refresh();
          }}
        >
          <a>删除</a>
        </Popconfirm>
      ),
    },
  ];

  // ── Tab 数据 ──────────────────────────────────────────────────────────

  const tabItems = frames.map((frame) => ({
    key: String(frame.id),
    label: frame.frameCode,
    children: (
      <div>
        {frame.frameCode.endsWith('-physical') ? (
          <ProTable<DATASOPHON.FrameServiceItemResponse>
            rowKey="id"
            search={false}
            toolBarRender={false}
            dataSource={frame.frameServiceList ?? []}
            columns={physicalColumns}
            pagination={{ pageSize: 10, showSizeChanger: false }}
          />
        ) : (
          <ProTable<DATASOPHON.FrameK8sServiceItemResponse>
            rowKey="id"
            search={false}
            toolBarRender={false}
            dataSource={frame.frameK8sServiceList ?? []}
            columns={k8sColumns}
            pagination={{ pageSize: 10, showSizeChanger: false }}
          />
        )}
      </div>
    ),
  }));

  // ── 渲染 ──────────────────────────────────────────────────────────────

  return (
    <PageContainer>
      {loading ? (
        <Spin />
      ) : frames.length === 0 ? (
        <Empty description="暂无数据" />
      ) : (
        <Tabs items={tabItems} />
      )}

      <Modal
        title={`编辑 DDL — ${ddlModal.serviceName}`}
        open={ddlModal.status !== 'closed'}
        destroyOnHidden
        width={800}
        onOk={handleSaveDdl}
        onCancel={() => setDdlModal(INITIAL_DDL_MODAL)}
        confirmLoading={ddlModal.status === 'saving'}
        okButtonProps={{ disabled: ddlModal.status !== 'ready' }}
        okText="保存"
        cancelText="取消"
      >
        {ddlModal.status === 'loading' ? (
          <Spin />
        ) : ddlModal.status === 'error' ? (
          <Empty description="DDL 加载失败，请关闭后重试" />
        ) : ddlModal.status !== 'closed' ? (
          <div
            style={{
              border: '1px solid #d9d9d9',
              borderRadius: 6,
              overflow: 'hidden',
            }}
          >
            <Editor
              height="clamp(200px, 60vh, 480px)"
              language="json"
              loading={<Spin />}
              value={ddlModal.content}
              onChange={(value) =>
                setDdlModal((prev) =>
                  prev.status === 'ready'
                    ? { ...prev, content: value ?? '' }
                    : prev,
                )
              }
              options={{
                ariaLabel: '服务 DDL JSON',
                automaticLayout: true,
                readOnly: ddlModal.status === 'saving',
                minimap: { enabled: false },
                scrollBeyondLastLine: false,
                wordWrap: 'on',
                fontFamily: '"Fira Code", "Fira Mono", Consolas, monospace',
                fontSize: 13,
              }}
            />
          </div>
        ) : null}
      </Modal>
    </PageContainer>
  );
};

export default FrameManage;
