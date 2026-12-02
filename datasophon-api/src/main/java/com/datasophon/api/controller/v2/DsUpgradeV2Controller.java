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
import com.datasophon.api.dto.dsupgrade.DsUpgradeStatusResponse;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.security.ImportedReadOnly;
import com.datasophon.api.service.ClusterRoleUserService;
import com.datasophon.api.service.dsupgrade.DsUpgradeService;
import com.datasophon.api.utils.SecurityUtils;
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

/** Authenticated DS upgrade preparation, status and recovery API. */
@RestController
@RequestMapping("/v2/cluster/{clusterId}/ds-upgrade")
@RequiredArgsConstructor
public class DsUpgradeV2Controller extends ApiController {

    private final DsUpgradeService dsUpgradeService;
    private final ClusterRoleUserService clusterRoleUserService;

    @ImportedReadOnly("准备 DS 升级")
    @PostMapping("/prepare")
    public ApiResponse<DsUpgradeStatusResponse> prepare(@PathVariable Integer clusterId,
                                                        @Valid @RequestBody DsUpgradePrepareRequest request,
                                                        @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        return ApiResponse.ok(dsUpgradeService.prepare(clusterId, request, user.getUsername()));
    }

    @GetMapping("/{upgradeId}")
    public ApiResponse<DsUpgradeStatusResponse> status(@PathVariable Integer clusterId,
                                                       @PathVariable String upgradeId,
                                                       @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        return ApiResponse.ok(dsUpgradeService.status(clusterId, upgradeId));
    }

    @GetMapping("/instances/{instanceId}/current")
    public ApiResponse<DsUpgradeStatusResponse> current(@PathVariable Integer clusterId,
                                                        @PathVariable Integer instanceId,
                                                        @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        return ApiResponse.ok(dsUpgradeService.current(clusterId, instanceId));
    }

    @ImportedReadOnly("取消未执行的 DS 升级")
    @PostMapping("/{upgradeId}/cancel")
    public ApiResponse<DsUpgradeStatusResponse> cancel(@PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                       @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        return ApiResponse.ok(dsUpgradeService.cancel(clusterId, upgradeId, user.getUsername()));
    }

    @ImportedReadOnly("收口 DS 失败新装尝试")
    @PostMapping("/{upgradeId}/close-failed-install")
    public ApiResponse<DsUpgradeStatusResponse> closeFailedInstall(
                                                                   @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                   @Valid @RequestBody DsUpgradeConfirmationRequest request,
                                                                   @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        return ApiResponse.ok(dsUpgradeService.closeFailedInstall(clusterId, upgradeId,
                request.getConfirmed(), user.getUsername()));
    }

    @ImportedReadOnly("确认停止新版 DS 角色")
    @PostMapping("/{upgradeId}/rollback/stop-confirmation")
    public ApiResponse<DsUpgradeStatusResponse> confirmRollbackStop(
                                                                    @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                    @Valid @RequestBody DsUpgradeConfirmationRequest request,
                                                                    @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        return ApiResponse.ok(dsUpgradeService.confirmRollbackStop(
                clusterId, upgradeId, request.getConfirmed(), user.getUsername()));
    }

    @ImportedReadOnly("确认 DS 数据库备份已恢复")
    @PostMapping("/{upgradeId}/rollback/restore-confirmation")
    public ApiResponse<DsUpgradeStatusResponse> confirmBackupRestored(
                                                                      @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                      @Valid @RequestBody DsUpgradeConfirmationRequest request,
                                                                      @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        return ApiResponse.ok(dsUpgradeService.confirmBackupRestored(clusterId, upgradeId,
                request.getConfirmed(), request.getBackupReference(), user.getUsername()));
    }

    @ImportedReadOnly("确认 DS 升级已通过 L06 验收")
    @PostMapping("/{upgradeId}/acceptance-confirmation")
    public ApiResponse<DsUpgradeStatusResponse> confirmAcceptance(
                                                                  @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                  @Valid @RequestBody DsUpgradeConfirmationRequest request,
                                                                  @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        return ApiResponse.ok(dsUpgradeService.accept(clusterId, upgradeId,
                request.getConfirmed(), user.getUsername()));
    }

    @ImportedReadOnly("核对 DS 中断命令")
    @PostMapping("/{upgradeId}/reconcile-interrupted")
    public ApiResponse<com.datasophon.api.dto.dsupgrade.DsUpgradeReconcileResponse> reconcileInterrupted(
                                                                                                         @PathVariable Integer clusterId, @PathVariable String upgradeId,
                                                                                                         @Valid @RequestBody com.datasophon.api.dto.dsupgrade.DsUpgradeReconcileRequest request,
                                                                                                         @RequestAttribute(Constants.SESSION_USER) UserInfoEntity user) {
        requireClusterManager(clusterId, user);
        return ApiResponse.ok(dsUpgradeService.reconcileInterrupted(clusterId, upgradeId, request.getCommandId(),
                request.getConfirmed(), user.getUsername()));
    }

    private void requireClusterManager(Integer clusterId, UserInfoEntity user) {
        if (user == null || (!SecurityUtils.isAdmin(user)
                && !clusterRoleUserService.isClusterManager(user.getId(), String.valueOf(clusterId)))) {
            throw new BusinessException("只有系统管理员或该集群管理员可以操作 DS 升级状态");
        }
    }
}
