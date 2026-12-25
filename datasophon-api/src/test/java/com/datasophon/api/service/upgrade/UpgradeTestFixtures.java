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

import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.util.List;

/** Shared inputs for upgrade admission, lifecycle strategy and recovery tests. */
public final class UpgradeTestFixtures {

    private UpgradeTestFixtures() {
    }

    public static ClusterServiceInstanceEntity instance(int id, String service) {
        var instance = new ClusterServiceInstanceEntity();
        instance.setId(id);
        instance.setServiceName(service);
        return instance;
    }

    static ServiceUpgradeAttemptEntity baseAttempt(String upgradeId, int clusterId, int instanceId) {
        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(upgradeId);
        attempt.setClusterId(clusterId);
        attempt.setServiceInstanceId(instanceId);
        return attempt;
    }

    static ServiceUpgradeAttemptEntity preparedUpgrade(String upgradeId, int clusterId, int instanceId, FrameServiceEntity target) {
        var attempt = baseAttempt(upgradeId, clusterId, instanceId);
        attempt.setOperationKind("UPGRADE");
        attempt.setPhase("PREPARED");
        attempt.setTargetFrameServiceId(target.getId());
        attempt.setTargetDdlMd5(target.getServiceJsonMd5());
        return attempt;
    }

    public static ServiceUpgradeAttemptEntity dsAttempt(String id, int instanceId, String operation) {
        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(id);
        attempt.setServiceInstanceId(instanceId);
        attempt.setServiceName("DS");
        attempt.setUpgradeMode("STATEFUL_FULL_STOP");
        attempt.setOperationKind(operation);
        return attempt;
    }

    public static ServiceNode masterNode(String name, CommandType type, String commandId, ServiceRoleInfo role) {
        var node = new ServiceNode();
        node.setServiceName(name);
        node.setCommandType(type);
        node.setCommandId(commandId);
        node.setMasterRoles(List.of(role));
        return node;
    }

    public static ServiceRoleInfo serviceRole(String name, String host, ServiceRoleType type) {
        var role = new ServiceRoleInfo();
        role.setName(name);
        role.setHostname(host);
        role.setRoleType(type);
        return role;
    }

    public static ServiceUpgradeReply dsSchemaReply(String id, ServiceUpgradeResult result, String fingerprint, String sha) {
        return ServiceUpgradeReply.newBuilder().setUpgradeId(id).setResult(result)
                .setSchemaVersion("3.4.3").setSchemaFingerprint(fingerprint).setTargetPackageSha256(sha).build();
    }

    static ServiceUpgradeReply recoveryReply(ServiceUpgradeRequest request, ServiceUpgradeResult result) {
        return ServiceUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId()).setCommandId(request.getCommandId())
                .setOriginalCommandId(request.getOriginalCommandId()).setTargetPackageSha256(request.getTargetPackageSha256())
                .setRecoveryStage(request.getRecoveryStage()).setResult(result).build();
    }

    public static ServiceUpgradeReply recoveryProtocolReply(ServiceUpgradeRequest request) {
        return recoveryReply(request, switch (request.getOperation()) {
            case REVOKE_COMMAND -> ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT;
            case CLOSE_RECOVERY -> ServiceUpgradeResult.RECOVERY_CLOSED;
            default -> ServiceUpgradeResult.RECOVERY_FENCE_READY;
        });
    }
}
