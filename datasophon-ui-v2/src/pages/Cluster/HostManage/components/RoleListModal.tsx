import { ModalForm } from '@ant-design/pro-components';
import { useRequest } from '@umijs/max';
import { Empty, Spin } from 'antd';
import React, { useState } from 'react';
import { getHostRoles } from '@/services/host';
import { roleObservation } from '@/utils/roleObservation';
import RoleObservation from '../../RoleObservation';

interface Props {
  clusterId: number;
  hostname: string;
  trigger: React.ReactElement;
}

function HostRoles({ clusterId, hostname }: Omit<Props, 'trigger'>) {
  const { data: roles, loading, error } = useRequest(
    () => getHostRoles(clusterId, hostname),
    { formatResult: (res) => res.data ?? [] },
  );
  if (loading) return <Spin />;
  if (error) return <Empty description="角色列表加载失败" />;
  if (!roles?.length) return <Empty description="暂无数据" />;

  return roles.map((role: DATASOPHON.HostRoleResponse) => (
    <div key={role.id} style={{ marginBottom: 12 }}>
      <strong>{role.serviceRoleName}</strong>
      <RoleObservation view={roleObservation(role)} />
    </div>
  ));
}

const RoleListModal: React.FC<Props> = ({ clusterId, hostname, trigger }) => {
  const [open, setOpen] = useState(false);
  return (
    <ModalForm
      title={`角色列表 - ${hostname}`}
      trigger={trigger}
      width={600}
      submitter={false}
      onOpenChange={setOpen}
      modalProps={{ destroyOnHidden: true, footer: false }}
    >
      {open && (
        <HostRoles
          key={`${clusterId}:${hostname}`}
          clusterId={clusterId}
          hostname={hostname}
        />
      )}
    </ModalForm>
  );
};

export default RoleListModal;
