import { useIntl } from '@umijs/max';
import { Select, Table, Tag } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import React, { useEffect, useRef, useState } from 'react';
import { listNewestServices } from '@/services/addService';

interface Props {
  clusterId: number;
  manifest: DATASOPHON.ManifestContext | null;
  active: boolean;
  /** 已勾选的服务（容器受控） */
  value: DATASOPHON.FrameService[];
  onChange: (rows: DATASOPHON.FrameService[]) => void;
}

/** 步骤 2：按部署清单选择待安装服务（清单中出现的服务默认勾选）。 */
const StepSelectService: React.FC<Props> = ({
  clusterId,
  manifest,
  active,
  value,
  onChange,
}) => {
  const [dataSource, setDataSource] = useState<DATASOPHON.FrameService[]>([]);
  const [loading, setLoading] = useState(false);
  const loaded = useRef<{
    clusterId: number;
    manifest: DATASOPHON.ManifestContext;
  } | null>(null);
  const intl = useIntl();

  const selectVersion = (row: DATASOPHON.FrameService, id: number) => {
    const option = row.availableVersions?.find(
      (item) => item.frameServiceId === id,
    );
    if (!option) return;
    const updated = {
      ...row,
      id,
      serviceVersion: option.serviceVersion,
      serviceDesc: option.serviceDesc,
    };
    setDataSource((rows) =>
      rows.map((item) =>
        item.serviceName === row.serviceName ? updated : item,
      ),
    );
    if (value.some((item) => item.serviceName === row.serviceName)) {
      onChange(
        value.map((item) =>
          item.serviceName === row.serviceName ? updated : item,
        ),
      );
    }
  };

  const columns: ColumnsType<DATASOPHON.FrameService> = [
    {
      title: '服务',
      dataIndex: 'label',
      ellipsis: true,
      render: (text, row) => text || row.serviceName,
    },
    { title: '描述', dataIndex: 'serviceDesc', ellipsis: true },
    {
      title: intl.formatMessage({ id: 'pages.addService.version' }),
      dataIndex: 'serviceVersion',
      width: 140,
      render: (_, row) =>
        !row.installed &&
        row.availableVersions &&
        row.availableVersions.length > 1 ? (
          <Select<number>
            aria-label={intl.formatMessage(
              { id: 'pages.addService.selectVersion' },
              { service: row.serviceName },
            )}
            className="w-full"
            value={row.id}
            options={row.availableVersions.map((version) => ({
              label: version.serviceVersion,
              value: version.frameServiceId,
            }))}
            onChange={(id) => selectVersion(row, id)}
          />
        ) : (
          row.serviceVersion
        ),
    },
    {
      title: '状态',
      dataIndex: 'installed',
      width: 90,
      render: (installed: boolean) =>
        installed ? <Tag color="green">已安装</Tag> : <Tag>未安装</Tag>,
    },
  ];

  useEffect(() => {
    if (!active || !manifest) return;
    if (
      loaded.current?.manifest === manifest &&
      loaded.current.clusterId === clusterId
    )
      return;
    let cancelled = false;
    setLoading(true);
    listNewestServices(clusterId, manifest)
      .then((res) => {
        if (cancelled) return;
        const list = res.data ?? [];
        loaded.current = { clusterId, manifest };
        setDataSource(list);
        onChange(list.filter((row) => row.selected && !row.installed));
      })
      .catch(() => {
        /* 全局错误处理已弹消息 */
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [active, clusterId, manifest, onChange]);

  return (
    <Table<DATASOPHON.FrameService>
      rowKey="serviceName"
      size="small"
      loading={loading}
      dataSource={dataSource}
      columns={columns}
      pagination={false}
      scroll={{ y: '40vh' }}
      className="mb-5"
      rowSelection={{
        selectedRowKeys: value.map((s) => s.serviceName),
        getCheckboxProps: (row) => ({ disabled: row.installed }),
        onChange: (_, rows) => onChange(rows),
      }}
    />
  );
};

export default StepSelectService;
