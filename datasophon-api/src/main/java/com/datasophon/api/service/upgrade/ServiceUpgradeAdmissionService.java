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

package com.datasophon.api.service.upgrade;

import com.datasophon.api.dto.upgrade.ServiceUpgradeCandidateResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeConfigPreviewResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeExecuteResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradePrepareRequest;
import com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeRequest;

import java.util.List;
import java.util.Map;

/**
 * Upgrade candidate discovery, configuration diff preview, admission, and command execution wiring.
 */
public interface ServiceUpgradeAdmissionService {

    ServiceUpgradeCandidateResponse candidates(Integer clusterId, Integer serviceInstanceId);

    ServiceUpgradeConfigPreviewResponse configPreview(Integer clusterId, Integer serviceInstanceId,
                                                      Integer targetFrameServiceId);

    ServiceUpgradeStatusResponse prepare(Integer clusterId, ServiceUpgradePrepareRequest request, String username);

    ServiceUpgradeExecuteResponse executeUpgrade(Integer clusterId, String upgradeId, String username);

    ServiceUpgradeStatusResponse current(Integer clusterId, Integer serviceInstanceId);

    ServiceUpgradeStatusResponse status(Integer clusterId, String upgradeId);

    ClusterServiceInstanceEntity lockInstanceForCommand(ClusterServiceInstanceEntity instance);

    void assertDeploymentAdmission(ClusterServiceInstanceEntity instance, FrameServiceEntity target,
                                   CommandType commandType);

    void registerDeployment(ClusterServiceInstanceEntity instance, FrameServiceEntity target,
                            CommandType commandType, String commandId);

    void assertCommandAdmission(ClusterServiceInstanceEntity instance, CommandType commandType, String commandId);

    void assertReplayAdmission(ServiceNode serviceNode);

    void assertCommandAllowed(Integer serviceInstanceId, String commandId, CommandType commandType);

    void bindTargetRoles(String upgradeId, List<ServiceRoleInfo> targetRoles);

    ServiceUpgradeAttemptEntity operatorStopAttempt(Integer serviceInstanceId, String commandId);

    boolean requiresLifecycleGuard(Integer serviceInstanceId);

    List<ServiceRoleInfo> targetRolesForOperatorStop(ServiceUpgradeAttemptEntity attempt,
                                                     List<String> selectedRoleHosts);

    void finishOperatorStop(Integer serviceInstanceId, String commandId);

    ServiceUpgradeAttemptEntity findByCommandId(String commandId);

    String upgradeIdForCommand(String commandId);

    String packageShaForCommand(String commandId);

    boolean isUpgradeCommand(String commandId);

    ServiceUpgradeAttemptEntity requireAttempt(String upgradeId);

    ServiceUpgradePolicy resolvePolicy(FrameServiceEntity service);

    ServiceUpgradePolicy resolveTargetPolicy(ServiceUpgradeAttemptEntity attempt);

    ServiceMigrationAdapter resolveMigrationAdapter(String serviceName, ServiceUpgradePolicy policy);

    List<ServiceRoleInfo> sourceRoles(ServiceUpgradeAttemptEntity attempt);

    List<ServiceRoleInfo> targetRoles(ServiceUpgradeAttemptEntity attempt);

    ServiceRoleInfo sourceMaster(ServiceUpgradeAttemptEntity attempt);

    void assertTargetRolesMatch(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles);

    void pinNodePlan(ServiceUpgradeAttemptEntity attempt);

    void openCommandFence(ServiceUpgradeAttemptEntity attempt, String commandId);

    /** 进程内 UseRoleGroup 缓存在 Master 重启或逐出后会丢失；缺失时按创建 DAG 时的同一规则从库回填。 */
    void restoreTargetRoleGroupCache(ServiceUpgradeAttemptEntity attempt);

    Map<Generators, List<ServiceConfig>> targetConfigFileMap(ServiceUpgradeAttemptEntity attempt,
                                                             ClusterServiceRoleGroupConfig savedConfig);

    ServiceUpgradeRequest nodeRequest(ServiceUpgradeAttemptEntity attempt, ServiceUpgradeOperation operation,
                                      ServiceRoleInfo role);
}
