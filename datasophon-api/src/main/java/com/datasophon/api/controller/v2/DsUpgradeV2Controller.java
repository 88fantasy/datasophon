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

package com.datasophon.api.controller.v2;

import com.datasophon.api.controller.ApiController;
import com.datasophon.api.dto.ApiResponse;
import com.datasophon.api.dto.dsupgrade.DsUpgradeConfirmationRequest;
import com.datasophon.api.dto.dsupgrade.DsUpgradePrepareRequest;
import com.datasophon.api.dto.dsupgrade.DsUpgradeReconcileRequest;
import com.datasophon.api.dto.dsupgrade.DsUpgradeReconcileResponse;
import com.datasophon.api.dto.dsupgrade.DsUpgradeStatusResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradePrepareRequest;
import com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.security.ImportedReadOnly;
import com.datasophon.api.service.ClusterRoleUserService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.api.utils.SecurityUtils;
import com.datasophon.common.Constants;
import com.datasophon.dao.entity.UserInfoEntity;

import org.apache.commons.lang3.StringUtils;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

/** Authenticated DS upgrade preparation, status and recovery API. */
@RestController
@RequestMapping("/v2/cluster/{clusterId}/ds-upgrade")
@RequiredArgsConstructor
public class DsUpgradeV2Controller extends ApiController {

    private final ServiceUpgradeService serviceUpgradeService;
    private final ClusterServiceInstanceService serviceInstances;
    private final ClusterRoleUserService clusterRoleUserService;

    @ImportedReadOnly("准备 DS 升级")
    @PostMapping("/prepare")
    public ApiResponse<DsUpgradeStatusResponse> prepare(@PathVariable Integer clusterId,
                                                        @Valid @RequestBody DsUpgradePrepareRequest request,
                                                        @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        if (request.getTargetFrameServiceId() == null || !Boolean.TRUE.equals(request.getSchedulingDrained())
                || !Boolean.TRUE.equals(request.getBackupRecoverabilityConfirmed())
                || StringUtils.isBlank(request.getBackupReference()) || StringUtils.isBlank(user.getUsername())) {
            throw new BusinessException("升级前必须确认调度已排空、备份可恢复，并提供备份引用");
        }
        requireDsInstance(clusterId, request.getServiceInstanceId());
        var upgradeRequest = new ServiceUpgradePrepareRequest();
        upgradeRequest.setServiceInstanceId(request.getServiceInstanceId());
        upgradeRequest.setTargetFrameServiceId(request.getTargetFrameServiceId());
        upgradeRequest.setSchedulingDrained(request.getSchedulingDrained());
        upgradeRequest.setBackupReference(request.getBackupReference());
        upgradeRequest.setBackupRecoverabilityConfirmed(request.getBackupRecoverabilityConfirmed());
        return ApiResponse.ok(serviceUpgradeService.prepare(clusterId, upgradeRequest, user.getUsername()).toLegacyStatus());
    }

    @GetMapping("/{upgradeId}")
    public ApiResponse<DsUpgradeStatusResponse> status(@PathVariable Integer clusterId,
                                                       @PathVariable String upgradeId,
                                                       @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        return ApiResponse.ok(requireDsAttempt(clusterId, upgradeId).toLegacyStatus());
    }

    @GetMapping("/instances/{instanceId}/current")
    public ApiResponse<DsUpgradeStatusResponse> current(@PathVariable Integer clusterId,
                                                        @PathVariable Integer instanceId,
                                                        @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        requireDsInstance(clusterId, instanceId);
        var attempt = serviceUpgradeService.current(clusterId, instanceId);
        return ApiResponse.ok(attempt == null ? null : attempt.toLegacyStatus());
    }

    @ImportedReadOnly("取消未执行的 DS 升级")
    @PostMapping("/{upgradeId}/cancel")
    public ApiResponse<DsUpgradeStatusResponse> cancel(@PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                       @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        requireDsAttempt(clusterId, upgradeId);
        return ApiResponse.ok(serviceUpgradeService.cancel(clusterId, upgradeId, user.getUsername()).toLegacyStatus());
    }

    @ImportedReadOnly("收口 DS 失败新装尝试")
    @PostMapping("/{upgradeId}/close-failed-install")
    public ApiResponse<DsUpgradeStatusResponse> closeFailedInstall(
                                                                   @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                   @Valid @RequestBody DsUpgradeConfirmationRequest request,
                                                                   @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        requireDsAttempt(clusterId, upgradeId);
        return ApiResponse.ok(serviceUpgradeService.closeFailedInstall(clusterId, upgradeId,
                request.getConfirmed(), request.getCleanupConfirmed(), request.getCleanupReason(), user.getUsername()).toLegacyStatus());
    }

    @ImportedReadOnly("确认停止新版 DS 角色")
    @PostMapping("/{upgradeId}/rollback/stop-confirmation")
    public ApiResponse<DsUpgradeStatusResponse> confirmRollbackStop(
                                                                    @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                    @Valid @RequestBody DsUpgradeConfirmationRequest request,
                                                                    @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        requireDsAttempt(clusterId, upgradeId);
        return ApiResponse.ok(serviceUpgradeService.confirmRollbackStop(
                clusterId, upgradeId, request.getConfirmed(), user.getUsername()).toLegacyStatus());
    }

    @ImportedReadOnly("确认 DS 数据库备份已恢复")
    @PostMapping("/{upgradeId}/rollback/restore-confirmation")
    public ApiResponse<DsUpgradeStatusResponse> confirmBackupRestored(
                                                                      @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                      @Valid @RequestBody DsUpgradeConfirmationRequest request,
                                                                      @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        requireDsAttempt(clusterId, upgradeId);
        return ApiResponse.ok(serviceUpgradeService.confirmBackupRestored(clusterId, upgradeId,
                request.getConfirmed(), request.getBackupReference(), user.getUsername()).toLegacyStatus());
    }

    @ImportedReadOnly("确认 DS 升级已通过 L06 验收")
    @PostMapping("/{upgradeId}/acceptance-confirmation")
    public ApiResponse<DsUpgradeStatusResponse> confirmAcceptance(
                                                                  @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                  @Valid @RequestBody DsUpgradeConfirmationRequest request,
                                                                  @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        requireDsAttempt(clusterId, upgradeId);
        return ApiResponse.ok(serviceUpgradeService.accept(clusterId, upgradeId,
                request.getConfirmed(), user.getUsername()).toLegacyStatus());
    }

    @ImportedReadOnly("核对 DS 中断命令")
    @PostMapping("/{upgradeId}/reconcile-interrupted")
    public ApiResponse<DsUpgradeReconcileResponse> reconcileInterrupted(
                                                                        @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                        @Valid @RequestBody DsUpgradeReconcileRequest request,
                                                                        @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        requireDsAttempt(clusterId, upgradeId);
        var result = serviceUpgradeService.reconcileInterrupted(clusterId, upgradeId, request.getCommandId(),
                request.getConfirmed(), user.getUsername());
        var checks = result.checks().stream()
                .map(check -> new DsUpgradeReconcileResponse.Check(
                        check.operation(), check.hostname(), check.verified(), check.result()))
                .toList();
        return ApiResponse.ok(new DsUpgradeReconcileResponse(
                result.reconciled(), result.commandId(), result.attempt().toLegacyStatus(), checks));
    }

    private void requireDsInstance(Integer clusterId, Integer instanceId) {
        var instance = instanceId == null ? null : serviceInstances.getById(instanceId);
        if (instance == null || !clusterId.equals(instance.getClusterId()) || !"DS".equalsIgnoreCase(instance.getServiceName())) {
            throw new BusinessException("DS 服务实例不存在或不属于指定集群");
        }
    }

    private ServiceUpgradeStatusResponse requireDsAttempt(Integer clusterId, String upgradeId) {
        var attempt = serviceUpgradeService.status(clusterId, upgradeId);
        if (!"DS".equalsIgnoreCase(attempt.getServiceName())) {
            throw new BusinessException("升级尝试不属于 DS 服务");
        }
        return attempt;
    }

    private void requireClusterManager(Integer clusterId, UserInfoEntity user) {
        if (user == null || (!SecurityUtils.isAdmin(user)
                && !clusterRoleUserService.isClusterManager(user.getId(), String.valueOf(clusterId)))) {
            throw new BusinessException("只有系统管理员或该集群管理员可以操作 DS 升级状态");
        }
    }
}
