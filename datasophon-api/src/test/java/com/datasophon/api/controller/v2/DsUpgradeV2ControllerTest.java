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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.datasophon.api.dto.dsupgrade.DsUpgradeStatusResponse;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.service.ClusterRoleUserService;
import com.datasophon.api.service.dsupgrade.DsUpgradeService;
import com.datasophon.common.Constants;
import com.datasophon.dao.entity.UserInfoEntity;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class DsUpgradeV2ControllerTest {
    private final DsUpgradeService service = mock(DsUpgradeService.class);
    private final ClusterRoleUserService managers = mock(ClusterRoleUserService.class);
    private final DsUpgradeV2Controller controller = new DsUpgradeV2Controller(service, managers);

    @Test
    void adminCanDiscoverUpgradeUsingTheInstanceRoute() throws Exception {
        DsUpgradeStatusResponse status = new DsUpgradeStatusResponse();
        status.setUpgradeId("upgrade-17");
        status.setPhase("AWAITING_ACCEPTANCE");
        when(service.current(5, 17)).thenReturn(status);
        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(get("/v2/cluster/5/ds-upgrade/instances/17/current")
                        .requestAttr(Constants.SESSION_USER, user(1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.upgradeId").value("upgrade-17"))
                .andExpect(jsonPath("$.data.phase").value("AWAITING_ACCEPTANCE"));
        verify(service).current(5, 17);
        verifyNoMoreInteractions(service);
    }

    @Test
    void currentClusterManagerCanQueryAndNoRecordIsSuccessfulNull() {
        when(managers.isClusterManager(7, "5")).thenReturn(true);
        var response = controller.current(5, 17, user(7));
        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getData()).isNull();
        verify(service).current(5, 17);
    }

    @Test
    void unrelatedManagerOrdinaryUserAndMissingUserAreRejectedBeforeQuery() {
        when(managers.isClusterManager(7, "6")).thenReturn(true);
        assertThatThrownBy(() -> controller.current(5, 17, user(7))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.current(5, 17, user(9))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.current(5, 17, null)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(service);
    }

    @Test
    void acceptanceStillRequiresTheSameClusterPermissionAndExplicitConfirmation() {
        var request = new com.datasophon.api.dto.dsupgrade.DsUpgradeConfirmationRequest();
        request.setConfirmed(true);
        assertThatThrownBy(() -> controller.confirmAcceptance(5, "upgrade-17", request, user(9)))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(service);
        when(managers.isClusterManager(7, "5")).thenReturn(true);
        var manager = user(7);
        manager.setUsername("cluster-manager");
        controller.confirmAcceptance(5, "upgrade-17", request, manager);
        verify(service).accept(5, "upgrade-17", true, "cluster-manager");
    }

    @Test
    void recoveryEndpointsCheckClusterPermissionAndUseAuthenticatedActor() throws Exception {
        var request = new com.datasophon.api.dto.dsupgrade.DsUpgradeConfirmationRequest();
        request.setConfirmed(true);
        assertThatThrownBy(() -> controller.cancel(5, "upgrade-17", user(9)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.closeFailedInstall(5, "install-17", request, user(9)))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(service);
        when(managers.isClusterManager(7, "5")).thenReturn(true);
        var manager = user(7);
        manager.setUsername("cluster-manager");
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(post("/v2/cluster/5/ds-upgrade/upgrade-17/cancel")
                .requestAttr(Constants.SESSION_USER, manager)).andExpect(status().isOk());
        mvc.perform(post("/v2/cluster/5/ds-upgrade/install-17/close-failed-install")
                .requestAttr(Constants.SESSION_USER, manager).contentType(MediaType.APPLICATION_JSON)
                .content("{\"confirmed\":true}")).andExpect(status().isOk());
        verify(service).cancel(5, "upgrade-17", "cluster-manager");
        verify(service).closeFailedInstall(5, "install-17", true, "cluster-manager");
    }

    @Test
    void interruptedReconciliationRequiresPermissionExactCommandAndAuthenticatedActor() throws Exception {
        var request = new com.datasophon.api.dto.dsupgrade.DsUpgradeReconcileRequest();
        request.setConfirmed(true);
        request.setCommandId("command");
        assertThatThrownBy(() -> controller.reconcileInterrupted(5, "upgrade", request, user(9))).isInstanceOf(BusinessException.class);
        verifyNoInteractions(service);
        when(managers.isClusterManager(7, "5")).thenReturn(true);
        var manager = user(7);
        manager.setUsername("cluster-manager");
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(post("/v2/cluster/5/ds-upgrade/upgrade/reconcile-interrupted")
                .requestAttr(Constants.SESSION_USER, manager).contentType(MediaType.APPLICATION_JSON)
                .content("{\"confirmed\":true,\"commandId\":\"command\"}")).andExpect(status().isOk());
        verify(service).reconcileInterrupted(5, "upgrade", "command", true, "cluster-manager");
        mvc.perform(post("/v2/cluster/5/ds-upgrade/upgrade/reconcile-interrupted")
                .requestAttr(Constants.SESSION_USER, manager).contentType(MediaType.APPLICATION_JSON)
                .content("{\"confirmed\":true,\"commandId\":\" \"}")).andExpect(status().isBadRequest());
        verifyNoMoreInteractions(service);
    }

    private static UserInfoEntity user(int id) {
        var user = new UserInfoEntity();
        user.setId(id);
        return user;
    }
}
