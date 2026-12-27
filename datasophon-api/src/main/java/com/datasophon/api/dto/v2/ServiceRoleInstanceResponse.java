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

package com.datasophon.api.dto.v2;

import com.datasophon.api.service.ServiceInstancePortResolver;
import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.ServiceRoleState;

import java.util.Date;
import java.util.List;

import lombok.Data;

/**
 * 服务角色实例响应体（v2）。
 *
 * <p>字段对应前端 {@code ServiceRoleInstanceInfo}：
 * <ul>
 *   <li>{@code serviceRoleState} — 枚举 {@link ServiceRoleState#name()}（英文字符串）</li>
 *   <li>{@code serviceRoleStateCode} — 枚举 {@link ServiceRoleState#getValue()}（整数）</li>
 * </ul>
 */
@Data
public class ServiceRoleInstanceResponse {

    private Integer id;
    private Integer serviceId;
    private String serviceRoleName;
    private String hostname;
    private Integer roleGroupId;
    private String roleGroupName;
    /** 枚举英文名，如 "RUNNING" / "STOP" / "EXISTS_ALARM"。 */
    private String serviceRoleState;
    /** 枚举数值，如 1 / 2 / 3。 */
    private Integer serviceRoleStateCode;
    /** NULL 表示尚无巡检记录。UNKNOWN 不改变上一次明确的角色状态和时间。 */
    private ProbeOutcome lastProbeStatus;
    private Boolean probeValid;
    private String lastProbeReason;
    private Date lastReliableTime;
    private Long observationSeq;
    private Integer clusterId;
    private Date createTime;
    /** 该角色实例当前监听的端口(可能多个)，由 controller 在 {@code fromList} 之后按实体逐条回填。 */
    private List<ServiceInstancePortResolver.RolePort> ports;

    /**
     * 可靠状态与最近探测结果分别返回，便于区分未探测、首次未知和失联前的可靠状态。
     */
    public static ServiceRoleInstanceResponse from(ClusterServiceRoleInstanceEntity entity) {
        if (entity == null) {
            return null;
        }
        ServiceRoleInstanceResponse r = new ServiceRoleInstanceResponse();
        r.setId(entity.getId());
        r.setServiceId(entity.getServiceId());
        r.setServiceRoleName(entity.getServiceRoleName());
        r.setHostname(entity.getHostname());
        r.setRoleGroupId(entity.getRoleGroupId());
        r.setRoleGroupName(entity.getRoleGroupName());

        ServiceRoleState state = entity.getServiceRoleState();
        if (state != null) {
            r.setServiceRoleState(state.name());
            r.setServiceRoleStateCode(state.getValue());
        }

        r.setLastProbeStatus(entity.getLastProbeStatus());
        r.setProbeValid(entity.getLastProbeStatus() == null ? null : entity.getLastProbeStatus() != ProbeOutcome.UNKNOWN);
        r.setLastProbeReason(entity.getLastProbeReason());
        r.setLastReliableTime(entity.getLastReliableTime());
        r.setObservationSeq(entity.getObservationSeq());
        r.setClusterId(entity.getClusterId());
        r.setCreateTime(entity.getCreateTime());
        return r;
    }

    public static List<ServiceRoleInstanceResponse> fromList(List<ClusterServiceRoleInstanceEntity> list) {
        if (list == null) {
            return List.of();
        }
        return list.stream().map(ServiceRoleInstanceResponse::from).toList();
    }
}
