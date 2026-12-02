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

import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;

import java.util.List;

/** Extension SPI for component-specific stateful schema checks and migrations during full-stop upgrades. */
public interface ServiceMigrationAdapter {

    boolean supports(String serviceName);

    /** Read-only source metadata / schema inspection during prepare admission. */
    DsUpgradeReply inspectBeforeMutation(String hostname, String upgradeId, Integer clusterId,
                                         Integer serviceInstanceId, String currentInstallDir,
                                         String sourceProgramVersion, String expectedFingerprint,
                                         ServiceUpgradePolicy policy);

    /** Empty database admission check before initial installation. */
    DsUpgradeReply inspectEmptyInstall(String hostname, GenerateServiceConfigCommand command);

    /** Pre-mutation source recheck under execution lock before stopping old roles. */
    void verifySourceBeforeMutation(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo master,
                                    ServiceUpgradePolicy policy,
                                    OperationRecorder recorder);

    /** Executes stateful schema initialization or migration under execution lock. */
    DsUpgradeReply executeSchemaStep(String hostname, ServiceUpgradeAttemptEntity attempt,
                                     DsUpgradeOperation operation, ServiceRoleInfo master,
                                     ServiceUpgradePolicy policy);

    /** Verifies schema and quiescence invariants before L06 acceptance or rollback backup restore. */
    void verifyPostMigration(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> targetRoles,
                             ServiceUpgradePolicy policy, OperationRecorder recorder);

    DsUpgradeReply verifyQuiescence(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo anchorRole,
                                    ServiceUpgradePolicy policy);

    DsUpgradeReply verifyRollbackSource(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo anchorRole,
                                        ServiceUpgradePolicy policy);

    @FunctionalInterface
    interface OperationRecorder {
        void record(String upgradeId, String operation, String hostname, String roleName, String result, DsUpgradeReply reply);
    }
}
