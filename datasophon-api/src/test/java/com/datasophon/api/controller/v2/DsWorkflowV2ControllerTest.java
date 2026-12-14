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

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.datasophon.api.enums.Status;
import com.datasophon.api.interceptor.UserPermissionHandler;
import com.datasophon.api.service.ClusterRoleUserService;
import com.datasophon.api.service.ds.DsWorkflowService;
import com.datasophon.common.Constants;
import com.datasophon.dao.entity.UserInfoEntity;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class DsWorkflowV2ControllerTest {
    private final DsWorkflowService service = mock(DsWorkflowService.class);
    private final ClusterRoleUserService managers = mock(ClusterRoleUserService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new DsWorkflowV2Controller(service))
            .addInterceptors(new UserPermissionHandler(managers))
            .setControllerAdvice(new V2ApiExceptionHandler()).build();

    @ParameterizedTest
    @ValueSource(strings = {"/projects", "/workflows", "/workflows/42/instances", "/instances/32/dag"})
    void unrelatedUserIsRejectedBeforeAnyDsQuery(String path) throws Exception {
        when(managers.isClusterManager(7, "2")).thenReturn(true);
        mvc.perform(get("/v2/ds" + path).param("clusterId", "1").param("projectCode", "41")
                .requestAttr(Constants.SESSION_USER, user(7)))
                .andExpect(status().is5xxServerError())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.errorMessage").value(Status.USER_NO_OPERATION_PERM.getMsg()));
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/projects", "/workflows", "/workflows/42/instances", "/instances/32/dag"})
    void adminCanQuery(String path) throws Exception {
        assertAllowed(path, 1);
        verifyNoInteractions(managers);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/projects", "/workflows", "/workflows/42/instances", "/instances/32/dag"})
    void onlyTargetClusterManagerCanQuery(String path) throws Exception {
        when(managers.isClusterManager(7, "1")).thenReturn(true);
        assertAllowed(path, 7);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/projects", "/workflows", "/workflows/42/instances", "/instances/32/dag"})
    void missingUserIsRejectedBeforeAnyDsQuery(String path) throws Exception {
        mvc.perform(get("/v2/ds" + path).param("clusterId", "1").param("projectCode", "41"))
                .andExpect(status().is5xxServerError())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorMessage").value(Status.USER_NO_OPERATION_PERM.getMsg()));
        verifyNoInteractions(service);
    }

    private void assertAllowed(String path, int userId) throws Exception {
        mvc.perform(get("/v2/ds" + path).param("clusterId", "1").param("projectCode", "41")
                .requestAttr(Constants.SESSION_USER, user(userId)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        switch (path) {
            case "/projects" -> verify(service).projects(1);
            case "/workflows" -> verify(service).workflows(1, 41L, 1, 20, null);
            case "/workflows/42/instances" -> verify(service).instances(1, 41L, 42L, 10);
            default -> verify(service).dag(1, 41L, 32);
        }
    }

    private static UserInfoEntity user(int id) {
        var user = new UserInfoEntity();
        user.setId(id);
        user.setUserType(2);
        return user;
    }
}
