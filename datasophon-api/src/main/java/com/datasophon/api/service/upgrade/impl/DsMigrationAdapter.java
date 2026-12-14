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

package com.datasophon.api.service.upgrade.impl;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.DsCommandDispatchContext;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.upgrade.ServiceMigrationAdapter;
import com.datasophon.api.service.upgrade.UpgradeJson;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.model.upgrade.NodePlanEntry;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;

import lombok.RequiredArgsConstructor;

/** DolphinScheduler schema inspection, migration, and quiescence adapter. */
@Component
@RequiredArgsConstructor
public class DsMigrationAdapter implements ServiceMigrationAdapter {

    private final WorkerCallAdapter workerCalls;

    @Override
    public boolean supports(String serviceName) {
        return "DS".equalsIgnoreCase(serviceName);
    }

    @Override
    public ServiceUpgradeReply inspectBeforeMutation(String hostname, String upgradeId, Integer clusterId,
                                                     Integer serviceInstanceId, String currentInstallDir,
                                                     String sourceProgramVersion, String expectedFingerprint,
                                                     ServiceUpgradePolicy policy) {
        ServiceUpgradeRequest.Builder request = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.INSPECT_SCHEMA)
                .setServiceName("DS")
                .setUpgradeId(upgradeId)
                .setClusterId(clusterId)
                .setServiceInstanceId(serviceInstanceId)
                .setCurrentInstallDir(currentInstallDir)
                .setSourceProgramVersion(sourceProgramVersion);
        if (StringUtils.isNotBlank(expectedFingerprint)) {
            request.setExpectedSchemaFingerprint(expectedFingerprint);
        }
        ServiceUpgradeReply reply = workerCalls.executeServiceUpgrade(hostname, request.build(), 60);
        if (reply == null || !upgradeId.equals(reply.getUpgradeId())
                || reply.getResult() != ServiceUpgradeResult.SCHEMA_VERSION_READ
                || StringUtils.isAnyBlank(reply.getSchemaVersion(), reply.getSchemaFingerprint())) {
            throw new BusinessException("DS 元数据库版本或身份读回失败，拒绝开工");
        }
        return reply;
    }

    @Override
    public ServiceUpgradeReply inspectEmptyInstall(String hostname, GenerateServiceConfigCommand command) {
        return workerCalls.inspectServiceInstall(hostname, command);
    }

    @Override
    public void verifySourceBeforeMutation(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo master,
                                           ServiceUpgradePolicy policy, OperationRecorder recorder) {
        String hostname = master.getHostname();
        ServiceUpgradeRequest inspect = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.INSPECT_SCHEMA)
                .setServiceName("DS")
                .setUpgradeId(attempt.getUpgradeId())
                .setClusterId(attempt.getClusterId())
                .setServiceInstanceId(attempt.getServiceInstanceId())
                .setCurrentInstallDir(attempt.getCurrentInstallDir())
                .setSourceProgramVersion(attempt.getSourceProgramVersion())
                .setExpectedSchemaFingerprint(attempt.getSchemaFingerprint())
                .build();
        ServiceUpgradeReply reply;
        try {
            reply = workerCalls.executeServiceUpgrade(hostname, inspect, 60);
        } catch (RuntimeException e) {
            recorder.record(attempt.getUpgradeId(), "SOURCE_SCHEMA_RECHECK", hostname, null, "INDETERMINATE", null);
            throw new BusinessException("DS 迁移前源库身份复核结果不确定，拒绝停止旧服务");
        }
        recorder.record(attempt.getUpgradeId(), "SOURCE_SCHEMA_RECHECK", hostname, null,
                reply == null ? "INDETERMINATE" : reply.getResult().name(), reply);
        if (!schemaReplyMatches(reply, attempt.getUpgradeId(), attempt.getSchemaFingerprint(),
                attempt.getSourceSchemaVersion())) {
            throw new BusinessException("DS 迁移前源库版本或身份与准备记录不一致，拒绝停止旧服务");
        }
    }

    @Override
    public void verifyPostMigration(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> targetRoles,
                                    ServiceUpgradePolicy policy, OperationRecorder recorder) {
        for (String hostname : targetRoles.stream().map(ServiceRoleInfo::getHostname).distinct().toList()) {
            ServiceUpgradeRequest verify = ServiceUpgradeRequest.newBuilder()
                    .setOperation(ServiceUpgradeOperation.VERIFY_SCHEMA)
                    .setServiceName("DS")
                    .setUpgradeId(attempt.getUpgradeId())
                    .setClusterId(attempt.getClusterId())
                    .setServiceInstanceId(attempt.getServiceInstanceId())
                    .setTargetInstallDir(attempt.getTargetInstallDir())
                    .setTargetVersion(attempt.getTargetProgramVersion())
                    .setTargetPackageSha256(attempt.getTargetPackageSha256())
                    .setExpectedSchemaFingerprint(attempt.getSchemaFingerprint())
                    .build();
            ServiceUpgradeReply reply;
            try {
                reply = workerCalls.executeServiceUpgrade(hostname, verify, 60);
            } catch (RuntimeException e) {
                recorder.record(attempt.getUpgradeId(), "ACCEPTANCE_SCHEMA_VERIFY", hostname, null, "INDETERMINATE", null);
                throw new BusinessException("DS 验收 schema 校验结果不确定：" + hostname);
            }
            boolean matched = schemaReplyMatches(reply, attempt.getUpgradeId(),
                    attempt.getSchemaFingerprint(), attempt.getTargetProgramVersion())
                    && reply.getResult() == ServiceUpgradeResult.SCHEMA_VERIFIED
                    && StringUtils.equalsIgnoreCase(attempt.getTargetPackageSha256(), reply.getTargetPackageSha256());
            recorder.record(attempt.getUpgradeId(), "ACCEPTANCE_SCHEMA_VERIFY", hostname, null,
                    matched ? "SCHEMA_VERIFIED" : "INDETERMINATE", reply);
            if (!matched) {
                throw new BusinessException("DS 验收目标库版本或身份未通过校验：" + hostname);
            }
        }
    }

    @Override
    public ServiceUpgradeReply verifyQuiescence(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo anchorRole,
                                                ServiceUpgradePolicy policy) {
        ServiceUpgradeRequest.Builder request = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE)
                .setServiceName("DS")
                .setUpgradeId(attempt.getUpgradeId())
                .setClusterId(attempt.getClusterId())
                .setServiceInstanceId(attempt.getServiceInstanceId())
                .setCurrentInstallDir(attempt.getCurrentInstallDir())
                .setSourceProgramVersion(attempt.getSourceProgramVersion())
                .setExpectedSchemaFingerprint(attempt.getSchemaFingerprint())
                .setTargetPackageSha256(attempt.getTargetPackageSha256())
                .setSchemaMutationDispatched(migrationMayHaveRun(attempt, anchorRole.getHostname()));
        var identity = DsCommandDispatchContext.currentForWorker();
        if (identity != null && identity.commandId().equals(attempt.getRecoveryCommandId())) {
            Map<String, NodePlanEntry> plan = UpgradeJson.fromJson(attempt.getNodePlanJson(), new TypeReference<>() {
            });
            NodePlanEntry entry = plan == null ? null : plan.get(anchorRole.getHostname());
            if (entry == null) {
                throw new BusinessException("迁移静默检查主机缺少固定恢复节点计划");
            }
            request.setCommandId(identity.commandId()).setNodeKind("ADDED".equals(entry.nodeKind()) ? ServiceNodeKind.ADDED : ServiceNodeKind.EXISTING)
                    .setCurrentInstallDir(StringUtils.defaultString(entry.currentInstallDir()))
                    .setTargetInstallDir(StringUtils.defaultString(entry.targetInstallDir()))
                    .setStableLink(StringUtils.defaultString(entry.stableLink()));
        } else if (StringUtils.isNotBlank(attempt.getCommandId())) {
            request.setCommandId(attempt.getCommandId());
        }
        return workerCalls.executeServiceUpgrade(anchorRole.getHostname(), request.build(), 60);
    }

    static boolean migrationMayHaveRun(ServiceUpgradeAttemptEntity attempt, String sourceMasterHostname) {
        Map<String, Object> nodes = UpgradeJson.parseObjectOrEmpty(attempt.getNodeStateJson());
        if (nodes.get(sourceMasterHostname) instanceof Map<?, ?> hostMap
                && hostMap.get("_service") instanceof Map<?, ?> serviceMap) {
            Object migrationState = serviceMap.get("MIGRATE_SCHEMA");
            if (migrationState != null && StringUtils.isNotBlank(migrationState.toString())
                    && !"REJECTED_UNTOUCHED".equals(migrationState.toString())) {
                return true;
            }
        }
        for (Object hostObj : nodes.values()) {
            if (!(hostObj instanceof Map<?, ?> hostMap)) {
                continue;
            }
            for (Object roleObj : hostMap.values()) {
                if (!(roleObj instanceof Map<?, ?> roleMap)) {
                    continue;
                }
                if (hasNonBlankKey(roleMap, "PREPARE_NODE")
                        || hasNonBlankKey(roleMap, "INSTALL_TARGET_ROLE")
                        || hasNonBlankKey(roleMap, "CONFIGURE_TARGET_ROLE")
                        || hasNonBlankKey(roleMap, "START_TARGET_ROLE")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasNonBlankKey(Map<?, ?> map, String key) {
        Object val = map.get(key);
        return val != null && StringUtils.isNotBlank(val.toString());
    }

    @Override
    public ServiceUpgradeReply verifyRollbackSource(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo anchorRole,
                                                    ServiceUpgradePolicy policy) {
        return inspectBeforeMutation(anchorRole.getHostname(), attempt.getUpgradeId(), attempt.getClusterId(),
                attempt.getServiceInstanceId(), attempt.getCurrentInstallDir(), attempt.getSourceProgramVersion(),
                attempt.getSchemaFingerprint(), policy);
    }

    private static boolean schemaReplyMatches(ServiceUpgradeReply reply, String upgradeId,
                                              String expectedFingerprint, String expectedVersion) {
        return reply != null
                && upgradeId.equals(reply.getUpgradeId())
                && Objects.equals(expectedFingerprint, reply.getSchemaFingerprint())
                && Objects.equals(expectedVersion, reply.getSchemaVersion());
    }
}
