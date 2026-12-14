/*
 * MIT License
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.datasophon.dao.mapper;

import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;

@Mapper
public interface ServiceUpgradeAttemptMapper extends BaseMapper<ServiceUpgradeAttemptEntity> {

    /** Batch projection for service polling; never expose receipts, backups or node snapshots. */
    @Select("""
            <script>
            SELECT upgrade_id, service_instance_id, service_name, upgrade_mode, operation_kind, phase,
                   source_program_version, target_program_version, observed_schema_version,
                   active_service_instance_id, command_id, update_time
            FROM t_ddh_service_upgrade_attempt
            WHERE id IN (
                SELECT COALESCE(MAX(CASE WHEN active_service_instance_id = service_instance_id THEN id END), MAX(id))
                FROM t_ddh_service_upgrade_attempt
                WHERE cluster_id = #{clusterId}
                  AND service_instance_id IN
                  <foreach collection="instanceIds" item="id" open="(" separator="," close=")">#{id}</foreach>
                  AND (active_service_instance_id = service_instance_id OR operation_kind = 'UPGRADE')
                GROUP BY service_instance_id
            )
            </script>
            """)
    List<ServiceUpgradeAttemptEntity> selectCurrentSummaries(@Param("clusterId") Integer clusterId,
                                                             @Param("instanceIds") List<Integer> instanceIds);

    /** Acceptance timestamp must match the currently registered target definition of the instance. */
    @Select("""
            <script>
            SELECT a.service_instance_id, MAX(a.accepted_time) AS accepted_time
            FROM t_ddh_service_upgrade_attempt a
            JOIN t_ddh_cluster_service_instance i ON i.id = a.service_instance_id
              AND i.cluster_id = a.cluster_id AND i.frame_service_id = a.target_frame_service_id
            WHERE a.cluster_id = #{clusterId} AND a.operation_kind = 'UPGRADE'
              AND a.phase = 'SUCCEEDED' AND a.accepted_time IS NOT NULL
              AND a.service_instance_id IN
              <foreach collection="instanceIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            GROUP BY a.service_instance_id
            </script>
            """)
    List<ServiceUpgradeAttemptEntity> selectAcceptedVersionTimes(@Param("clusterId") Integer clusterId,
                                                                 @Param("instanceIds") List<Integer> instanceIds);
}
