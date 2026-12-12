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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.datasophon.api.dto.upgrade.ServiceUpgradeExecuteResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeReconcileResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.interceptor.ImportedClusterGuardInterceptor;
import com.datasophon.api.security.ClusterManagerGuard;
import com.datasophon.api.security.ImportedClusterWriteGuard;
import com.datasophon.api.service.ClusterRoleUserService;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.common.Constants;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.UserInfoEntity;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ServiceUpgradeV2ControllerTest {

    private static final String BASE = "/v2/cluster/5/service-upgrades";
    private static final String CONFIRMED = "{\"confirmed\":true}";

    private final ServiceUpgradeService service = mock(ServiceUpgradeService.class);
    private final ClusterRoleUserService managers = mock(ClusterRoleUserService.class);
    private final ServiceUpgradeV2Controller controller = new ServiceUpgradeV2Controller(service, new ClusterManagerGuard(managers));
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

    @Test
    void anonymousAndOrdinaryUsersReceiveHttpForbidden() throws Exception {
        var withAdvice = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new V2ApiExceptionHandler()).build();
        var anonymous = withAdvice.perform(get(BASE + "/instances/17/current")).andReturn();
        var ordinary = withAdvice.perform(get(BASE + "/instances/17/current")
                .requestAttr(Constants.SESSION_USER, user(9))).andReturn();
        assertThat(List.of(anonymous.getResponse().getStatus(), ordinary.getResponse().getStatus()))
                .containsExactly(403, 403);
        verifyNoInteractions(service);
    }

    @Test
    void candidatesPreviewAndPrepareUseRequestedInstanceTargetAndOverrides() throws Exception {
        var admin = user(1);
        mvc.perform(get(BASE + "/instances/17/candidates").requestAttr(Constants.SESSION_USER, admin))
                .andExpect(status().isOk());
        postAs("/instances/17/config-preview", "{\"targetFrameServiceId\":23}", admin).andExpect(status().isOk());
        postAs("/prepare", """
                {"serviceInstanceId":17,"targetFrameServiceId":23,"schedulingDrained":true,
                 "backupRecoverabilityConfirmed":true,"backupReference":"backup","configOverrides":{"workers":4}}
                """, admin).andExpect(status().isOk());
        verify(service).candidates(5, 17);
        verify(service).configPreview(5, 17, 23);
        verify(service).prepare(eq(5), argThat(request -> request.getServiceInstanceId() == 17
                && request.getTargetFrameServiceId() == 23 && request.getSchedulingDrained()
                && request.getBackupRecoverabilityConfirmed() && "backup".equals(request.getBackupReference())
                && Integer.valueOf(4).equals(request.getConfigOverrides().get("workers"))), eq("operator"));
    }

    @Test
    void currentAndHistoricalStatusExposeProgressAndRequiredConfirmation() throws Exception {
        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId("u");
        attempt.setPhase("ROLLBACK_WAIT_BACKUP_RESTORE");
        attempt.setNodeStateJson("""
                {"ddh-01":{"_service":{"PREPARE_NODE":"NODE_PREPARED","nodeOriginalState":{"path":"/secret"}},
                          "DSMaster":{"STOP_TARGET":"SUCCESS","TARGET_ROLE_METADATA_CREATE":"CREATED:1"}}}
                """);
        var snapshot = ServiceUpgradeStatusResponse.from(attempt);
        when(service.current(5, 17)).thenReturn(snapshot);
        when(service.status(5, "u")).thenReturn(snapshot);
        for (String route : new String[]{"/instances/17/current", "/u"}) {
            mvc.perform(get(BASE + route).requestAttr(Constants.SESSION_USER, user(1)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.upgradeId").value("u"))
                    .andExpect(jsonPath("$.data.nodeProgress.length()").value(2))
                    .andExpect(jsonPath("$.data.nodeProgress[0].hostname").value("ddh-01"))
                    .andExpect(jsonPath("$.data.nodeProgress[1].roleName").value("DSMaster"))
                    .andExpect(jsonPath("$.data.pendingConfirmations[0]").value("BACKUP_RESTORE"));
        }
    }

    @Test
    void executeReturnsStringDagIdAndCommandIdToClusterManager() throws Exception {
        when(managers.isClusterManager(7, "5")).thenReturn(true);
        when(service.executeUpgrade(5, "u", "operator")).thenReturn(
                new ServiceUpgradeExecuteResponse("u", 17, "STATELESS_DIRECT", "PREPARED", "cmd", "dag-123"));
        postAs("/u/execute", null, user(7))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.commandId").value("cmd"))
                .andExpect(jsonPath("$.data.dagId").value("dag-123"));
    }

    @Test
    void recoveryRoutesUseTheAuthenticatedActorAndExactConfirmation() throws Exception {
        when(managers.isClusterManager(7, "5")).thenReturn(true);
        var manager = user(7);
        when(service.reconcileInterrupted(5, "u", "cmd", true, "operator"))
                .thenReturn(new ServiceUpgradeReconcileResponse(false, "cmd", null,
                        List.of(new ServiceUpgradeReconcileResponse.Check("COMMAND", "ddh-01", false, "UNKNOWN"))));
        postAs("/u/cancel", null, manager).andExpect(status().isOk());
        postAs("/u/close-failed-install", CONFIRMED, manager).andExpect(status().isOk());
        postAs("/u/reconcile-interrupted", "{\"confirmed\":true,\"commandId\":\"cmd\"}", manager)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.commandId").value("cmd"))
                .andExpect(jsonPath("$.data.checks[0].hostname").value("ddh-01"))
                .andExpect(jsonPath("$.data.reconciled").value(false));
        postAs("/u/acceptance-confirmation", CONFIRMED, manager).andExpect(status().isOk());
        postAs("/u/rollback/stop-confirmation", CONFIRMED, manager).andExpect(status().isOk());
        postAs("/u/rollback/restore-confirmation", "{\"confirmed\":true,\"backupReference\":\"backup\"}", manager)
                .andExpect(status().isOk());
        postAs("/u/rollback/execute", "{\"confirmed\":false}", manager).andExpect(status().isOk());
        verify(service).cancel(5, "u", "operator");
        verify(service).closeFailedInstall(5, "u", true, null, null, "operator");
        verify(service).reconcileInterrupted(5, "u", "cmd", true, "operator");
        verify(service).accept(5, "u", true, "operator");
        verify(service).confirmRollbackStop(5, "u", true, "operator");
        verify(service).confirmBackupRestored(5, "u", true, "backup", "operator");
        verify(service).rollbackStateless(5, "u", false, "operator");
    }

    @Test
    void failedInstallCleanupConfirmationAndReasonReachTheAuthenticatedServiceCall() throws Exception {
        postAs("/u/close-failed-install", """
                {"confirmed":true,"cleanupConfirmed":true,"cleanupReason":"isolated files and database cleaned"}
                """, user(1)).andExpect(status().isOk());
        verify(service).closeFailedInstall(5, "u", true, true, "isolated files and database cleaned", "operator");
    }

    @Test
    void invalidParametersAndOtherClusterManagerDoNotReachService() throws Exception {
        postAs("/instances/17/config-preview", "{}", user(1)).andExpect(status().isBadRequest());
        postAs("/u/reconcile-interrupted", "{\"confirmed\":true,\"commandId\":\" \"}", user(1))
                .andExpect(status().isBadRequest());
        when(managers.isClusterManager(7, "6")).thenReturn(true);
        var withAdvice = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new V2ApiExceptionHandler()).build();
        withAdvice.perform(post(BASE + "/u/execute").requestAttr(Constants.SESSION_USER, user(7)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorMessage").value("当前用户没有操作权限"))
                .andExpect(jsonPath("$.errorCode").value(403));
        verifyNoInteractions(service);
    }

    @Test
    void clusterManagerCanReadCurrentWhenNoAttemptExists() throws Exception {
        when(managers.isClusterManager(7, "5")).thenReturn(true);
        mvc.perform(get(BASE + "/instances/17/current").requestAttr(Constants.SESSION_USER, user(7)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data").doesNotExist());
        verify(service).current(5, 17);
    }

    @Test
    void unrelatedManagerAndOrdinaryUserCannotReadCurrentOrMutateAttempts() throws Exception {
        when(managers.isClusterManager(7, "6")).thenReturn(true);
        var withAdvice = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new V2ApiExceptionHandler()).build();
        for (var user : List.of(user(7), user(9))) {
            withAdvice.perform(get(BASE + "/instances/17/current").requestAttr(Constants.SESSION_USER, user))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value(403));
            for (String action : List.of("cancel", "close-failed-install", "acceptance-confirmation", "reconcile-interrupted")) {
                withAdvice.perform(post(BASE + "/u/" + action).requestAttr(Constants.SESSION_USER, user)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"confirmed\":true,\"commandId\":\"cmd\"}"))
                        .andExpect(jsonPath("$.errorMessage").value("当前用户没有操作权限"))
                        .andExpect(status().isForbidden()).andExpect(jsonPath("$.errorCode").value(403));
            }
        }
        verifyNoInteractions(service);
    }

    @Test
    void importedClusterCannotExecuteUpgrade() throws Exception {
        var guard = mock(ImportedClusterWriteGuard.class);
        doThrow(new BusinessException("接管集群只读")).when(guard).requireWritable(5, "执行服务升级");
        MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new ImportedClusterGuardInterceptor(guard))
                .setControllerAdvice(new V2ApiExceptionHandler()).build()
                .perform(post(BASE + "/u/execute").requestAttr(Constants.SESSION_USER, user(1)))
                .andExpect(jsonPath("$.errorMessage").value("接管集群只读"))
                .andExpect(jsonPath("$.errorCode").value(500));
        verifyNoInteractions(service);
    }

    @Test
    void executePreservesBusinessErrorFromTheUpgradeEngine() throws Exception {
        when(service.executeUpgrade(5, "u", "operator")).thenThrow(new BusinessException("升级尝试不属于指定集群"));
        MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new V2ApiExceptionHandler()).build()
                .perform(post(BASE + "/u/execute").requestAttr(Constants.SESSION_USER, user(1)))
                .andExpect(jsonPath("$.errorMessage").value("升级尝试不属于指定集群"))
                .andExpect(jsonPath("$.errorCode").value(500));
    }

    private ResultActions postAs(String route, String body, UserInfoEntity user) throws Exception {
        var request = post(BASE + route).requestAttr(Constants.SESSION_USER, user);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(request);
    }

    private static UserInfoEntity user(int userId) {
        var user = new UserInfoEntity();
        user.setId(userId);
        user.setUsername("operator");
        return user;
    }
}
