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

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;

import java.util.Comparator;
import java.util.List;

import lombok.extern.slf4j.Slf4j;

/**
 * Centralizes role stop receipt interpretation and failure persistence across deployment and rollback paths (N3).
 */
@Slf4j
public final class ServiceRoleStopHelper {

    public static final String DS_STOP_VERIFIED = "DS_STOP_VERIFIED";
    public static final String DS_ABSENT_STOP_VERIFIED = "DS_ABSENT_STOP_VERIFIED";
    public static final String STOP_VERIFIED = "STOP_VERIFIED";
    private static final String OTEL_RESERVED_STOP_VERIFIED = "OTEL_RESERVED_STOP_VERIFIED";
    public static final String CLIENT_NO_PROCESS = "CLIENT_NO_PROCESS";

    private ServiceRoleStopHelper() {
    }

    @FunctionalInterface
    public interface StopRecorder {
        void record(String operation, String hostname, String roleName, String outcome);
    }

    @FunctionalInterface
    public interface FailureStopper {
        void fail(String operation, String outcome);
    }

    public static void stopRolesReverseSorted(List<ServiceRoleInfo> roles,
                                              String serviceName,
                                              String upgradeId,
                                              String targetSha256,
                                              String operation,
                                              StopRecorder recorder,
                                              FailureStopper failureStopper) {
        if (roles == null || roles.isEmpty()) {
            return;
        }
        List<ServiceRoleInfo> ordered = roles.stream()
                .sorted(Comparator.comparing(ServiceRoleInfo::getSortNum,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        boolean requiresStrictDsStop = "DS".equalsIgnoreCase(serviceName);
        for (ServiceRoleInfo role : ordered) {
            if (role.getRoleType() == ServiceRoleType.CLIENT) {
                recorder.record(operation, role.getHostname(), role.getName(), CLIENT_NO_PROCESS);
                continue;
            }
            role.setCommandType(CommandType.STOP_SERVICE);
            role.setUpgradeId(upgradeId);
            role.setExpectedPackageSha256(targetSha256);
            recorder.record(operation, role.getHostname(), role.getName(), "IN_PROGRESS");
            try {
                ExecResult result = ServiceLifecycleUtils.stopService(role);
                // Only recovery of an owned target can receive this grant-scoped Worker proof.
                boolean reserved = "OTELCOLLECTOR".equalsIgnoreCase(serviceName) && "OtelCollector".equals(role.getName())
                        && upgradeId != null && !upgradeId.isBlank() && targetSha256 != null && !targetSha256.isBlank()
                        && ("STATELESS_ROLLBACK_STOP".equals(operation) || "ROLLBACK_STOP_TARGET".equals(operation))
                        && result != null && result.isSuccess() && OTEL_RESERVED_STOP_VERIFIED.equals(result.getExecOut());
                boolean verified = reserved || isStopVerified(result, requiresStrictDsStop);
                recorder.record(operation, role.getHostname(), role.getName(),
                        verified ? result.getExecOut() : "INDETERMINATE");
                if (!verified) {
                    failureStopper.fail(operation, "INDETERMINATE");
                    throw new BusinessException("角色停止未获得明确退出回执：" + role.getName() + " @ " + role.getHostname());
                }
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                log.error("停止角色 {} @ {} 异常: {}", role.getName(), role.getHostname(), e.getMessage(), e);
                recorder.record(operation, role.getHostname(), role.getName(), "INDETERMINATE");
                failureStopper.fail(operation, "INDETERMINATE");
                throw new BusinessException("角色停止结果不确定：" + role.getName() + " @ " + role.getHostname() + ": " + e.getMessage(), e);
            }
        }
    }

    public static boolean isStopVerified(ExecResult result, boolean requireDsMarker) {
        if (result == null || !result.isSuccess()) {
            return false;
        }
        return (requireDsMarker ? DS_STOP_VERIFIED : STOP_VERIFIED).equals(result.getExecOut());
    }

    public static boolean isStoppedStatus(ExecResult status, boolean requireDsMarker) {
        return status != null && !status.isSuccess()
                && (requireDsMarker ? DS_STOP_VERIFIED : STOP_VERIFIED).equals(status.getExecOut());
    }
}
