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

package com.datasophon.api.master.strategy;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.upgrade.ServiceMigrationAdapter;
import com.datasophon.api.service.upgrade.ServiceUpgradeAdmissionService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;

/** Fresh collaborators per test. Only opt into a successful lock when the scenario requires it. */
abstract class UpgradeStrategyFixture {
    final ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
    final ServiceUpgradeAdmissionService admission = mock(ServiceUpgradeAdmissionService.class);
    final ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
    final WorkerCallAdapter workers = mock(WorkerCallAdapter.class);
    final ServiceRoleExecutor executor = mock(ServiceRoleExecutor.class);
    final ClusterServiceRoleGroupConfigService configs = mock(ClusterServiceRoleGroupConfigService.class);

    static void stubDeploymentChecks(ServiceUpgradeService upgrades, ServiceUpgradeAdmissionService admission) {
        doReturn(mock(ServiceMigrationAdapter.class))
                .when(admission).resolveMigrationAdapter(eq("DS"), any());
        doReturn("b".repeat(64)).when(upgrades).inspectInstallDatabase(
                any(ServiceUpgradeAttemptEntity.class), any(ServiceRoleInfo.class), anyString());
        doNothing().when(admission).openCommandFence(
                any(ServiceUpgradeAttemptEntity.class), anyString());
    }

    static void runInMockedInstanceLock(ServiceUpgradeService upgrades) {
        doAnswer(invocation -> {
            invocation.getArgument(3, Runnable.class).run();
            return null;
        }).when(upgrades).executeWithInstanceLock(anyInt(), anyString(), any(CommandType.class), any(Runnable.class));
    }
}
