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
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;

import java.util.Date;
import java.util.List;

import lombok.Data;
import lombok.EqualsAndHashCode;

/** 服务角色实例响应体（v2）。 */
@Data
@EqualsAndHashCode(callSuper = true)
public class ServiceRoleInstanceResponse extends RoleObservationResponse {

    private Integer id;
    private Integer serviceId;
    private String serviceRoleName;
    private String hostname;
    private Integer roleGroupId;
    private String roleGroupName;
    private Integer clusterId;
    private Date createTime;
    /** 该角色实例当前监听的端口(可能多个)，由 controller 在 {@code fromList} 之后按实体逐条回填。 */
    private List<ServiceInstancePortResolver.RolePort> ports;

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
        r.readObservation(entity);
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
