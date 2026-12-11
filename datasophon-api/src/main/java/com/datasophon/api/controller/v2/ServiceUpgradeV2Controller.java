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
import com.datasophon.api.dto.upgrade.ServiceUpgradeCandidateResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeConfigPreviewRequest;
import com.datasophon.api.dto.upgrade.ServiceUpgradeConfigPreviewResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeConfirmationRequest;
import com.datasophon.api.dto.upgrade.ServiceUpgradeExecuteResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradePrepareRequest;
import com.datasophon.api.dto.upgrade.ServiceUpgradeReconcileRequest;
import com.datasophon.api.dto.upgrade.ServiceUpgradeReconcileResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse;
import com.datasophon.api.security.ClusterManagerGuard;
import com.datasophon.api.security.ImportedReadOnly;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.common.Constants;
import com.datasophon.dao.entity.UserInfoEntity;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

/** Authenticated single-service upgrade API. */
@RestController
@RequestMapping("/v2/cluster/{clusterId}/service-upgrades")
@RequiredArgsConstructor
public class ServiceUpgradeV2Controller extends ApiController {

    private final ServiceUpgradeService serviceUpgradeService;
    private final ClusterManagerGuard clusterManagerGuard;

    @GetMapping("/instances/{instanceId}/candidates")
    public ApiResponse<ServiceUpgradeCandidateResponse> candidates(
                                                                   @PathVariable Integer clusterId, @PathVariable Integer instanceId,
                                                                   @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.candidates(clusterId, instanceId));
    }

    @PostMapping("/instances/{instanceId}/config-preview")
    public ApiResponse<ServiceUpgradeConfigPreviewResponse> configPreview(
                                                                          @PathVariable Integer clusterId, @PathVariable Integer instanceId,
                                                                          @Valid @RequestBody ServiceUpgradeConfigPreviewRequest request,
                                                                          @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.configPreview(clusterId, instanceId, request.getTargetFrameServiceId()));
    }

    @ImportedReadOnly("执行服务升级")
    @PostMapping("/{upgradeId}/execute")
    public ApiResponse<ServiceUpgradeExecuteResponse> execute(
                                                              @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                              @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.executeUpgrade(clusterId, upgradeId, user.getUsername()));
    }

    @ImportedReadOnly("回滚无状态服务升级")
    @PostMapping("/{upgradeId}/rollback/execute")
    public ApiResponse<ServiceUpgradeStatusResponse> rollbackStateless(
                                                                       @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                       @Valid @RequestBody ServiceUpgradeConfirmationRequest request,
                                                                       @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.rollbackStateless(clusterId, upgradeId,
                request.getConfirmed(), user.getUsername()));
    }

    @ImportedReadOnly("准备服务升级")
    @PostMapping("/prepare")
    public ApiResponse<ServiceUpgradeStatusResponse> prepare(@PathVariable Integer clusterId,
                                                             @Valid @RequestBody ServiceUpgradePrepareRequest request,
                                                             @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.prepare(clusterId, request, user.getUsername()));
    }

    @GetMapping("/{upgradeId}")
    public ApiResponse<ServiceUpgradeStatusResponse> status(@PathVariable Integer clusterId,
                                                            @PathVariable String upgradeId,
                                                            @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.status(clusterId, upgradeId));
    }

    @GetMapping("/instances/{instanceId}/current")
    public ApiResponse<ServiceUpgradeStatusResponse> current(@PathVariable Integer clusterId,
                                                             @PathVariable Integer instanceId,
                                                             @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.current(clusterId, instanceId));
    }

    @ImportedReadOnly("取消未执行的服务升级")
    @PostMapping("/{upgradeId}/cancel")
    public ApiResponse<ServiceUpgradeStatusResponse> cancel(@PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                            @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.cancel(clusterId, upgradeId, user.getUsername()));
    }

    @ImportedReadOnly("收口服务失败新装尝试")
    @PostMapping("/{upgradeId}/close-failed-install")
    public ApiResponse<ServiceUpgradeStatusResponse> closeFailedInstall(
                                                                        @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                        @Valid @RequestBody ServiceUpgradeConfirmationRequest request,
                                                                        @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.closeFailedInstall(clusterId, upgradeId,
                request.getConfirmed(), request.getCleanupConfirmed(), request.getCleanupReason(), user.getUsername()));
    }

    @ImportedReadOnly("确认停止新版服务角色")
    @PostMapping("/{upgradeId}/rollback/stop-confirmation")
    public ApiResponse<ServiceUpgradeStatusResponse> confirmRollbackStop(
                                                                         @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                         @Valid @RequestBody ServiceUpgradeConfirmationRequest request,
                                                                         @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.confirmRollbackStop(
                clusterId, upgradeId, request.getConfirmed(), user.getUsername()));
    }

    @ImportedReadOnly("确认服务备份已恢复")
    @PostMapping("/{upgradeId}/rollback/restore-confirmation")
    public ApiResponse<ServiceUpgradeStatusResponse> confirmBackupRestored(
                                                                           @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                           @Valid @RequestBody ServiceUpgradeConfirmationRequest request,
                                                                           @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.confirmBackupRestored(clusterId, upgradeId,
                request.getConfirmed(), request.getBackupReference(), user.getUsername()));
    }

    @ImportedReadOnly("确认服务升级已通过验收")
    @PostMapping("/{upgradeId}/acceptance-confirmation")
    public ApiResponse<ServiceUpgradeStatusResponse> confirmAcceptance(
                                                                       @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                       @Valid @RequestBody ServiceUpgradeConfirmationRequest request,
                                                                       @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.accept(clusterId, upgradeId,
                request.getConfirmed(), user.getUsername()));
    }

    @ImportedReadOnly("核对服务中断命令")
    @PostMapping("/{upgradeId}/reconcile-interrupted")
    public ApiResponse<ServiceUpgradeReconcileResponse> reconcileInterrupted(
                                                                             @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                             @Valid @RequestBody ServiceUpgradeReconcileRequest request,
                                                                             @RequestAttribute(value = Constants.SESSION_USER, required = false) UserInfoEntity user) {
        clusterManagerGuard.requireClusterManager(clusterId, user);
        return ApiResponse.ok(serviceUpgradeService.reconcileInterrupted(clusterId, upgradeId, request.getCommandId(),
                request.getConfirmed(), user.getUsername()));
    }
}
