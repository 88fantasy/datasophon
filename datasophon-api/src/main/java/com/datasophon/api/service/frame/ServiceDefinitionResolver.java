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

package com.datasophon.api.service.frame;

import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;

import java.util.List;

/**
 * Resolves exact frame service and role definitions bound to a cluster service instance,
 * preventing multi-version DDL refreshes from drifting installed instances.
 */
public interface ServiceDefinitionResolver {

    FrameServiceEntity resolveForInstance(ClusterServiceInstanceEntity instance);

    FrameServiceEntity resolveForServiceId(Integer serviceInstanceId);

    FrameServiceEntity resolveForClusterAndService(Integer clusterId, String serviceName);

    ServiceInfo resolveServiceInfoForInstance(ClusterServiceInstanceEntity instance);

    FrameServiceRoleEntity resolveRoleForInstance(ClusterServiceInstanceEntity instance, String roleName);

    ServiceRoleInfo resolveRoleInfoForInstance(ClusterServiceInstanceEntity instance, String roleName);

    List<FrameServiceEntity> resolveUpgradeCandidates(Integer clusterId, Integer instanceId);
}
