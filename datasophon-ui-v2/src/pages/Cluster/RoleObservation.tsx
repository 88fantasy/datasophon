import { Tag } from 'antd';
import type { RoleObservationView } from '@/utils/roleObservation';

export default function RoleObservation({
  view,
}: {
  view: RoleObservationView;
}) {
  return (
    <section aria-label="角色状态">
      <Tag color={view.color} style={{ marginInlineEnd: 6 }}>
        {view.label}
      </Tag>
      {view.reason}
      {view.registration && <div>当前登记状态 {view.registration}</div>}
      {view.time && (
        <div>
          上次有效探测时间{' '}
          <time style={{ whiteSpace: 'nowrap' }}>{view.time}</time>
        </div>
      )}
    </section>
  );
}
