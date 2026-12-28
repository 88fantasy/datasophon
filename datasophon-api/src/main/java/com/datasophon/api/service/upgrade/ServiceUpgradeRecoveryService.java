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

import com.datasophon.api.dto.upgrade.ServiceUpgradeReconcileResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse;

/**
 * Upgrade acceptance, cancellation, failed-install closure, interrupted-command reconciliation, and rollback.
 */
public interface ServiceUpgradeRecoveryService {

    /** An observation from the ordinary command journal. Never an authorization to reconcile or dispatch. */
    record CommandHint(int clusterId, int instanceId, String serviceName, String commandId, int commandType,
                       String upgradeId, String phase, int lockVersion, boolean conflictingEvidence) {
    }

    enum HintResult {
        MANUAL_REVIEW, CONFLICT, STALE, REVOKED, OPERATOR_STOP, ROLLBACK
    }

    HintResult inspectCommandHint(CommandHint hint);

    ServiceUpgradeStatusResponse cancel(Integer clusterId, String upgradeId, String username);

    ServiceUpgradeStatusResponse closeFailedInstall(Integer clusterId, String upgradeId, Boolean confirmed,
                                                    Boolean cleanupConfirmed, String cleanupReason, String username);

    ServiceUpgradeReconcileResponse reconcileInterrupted(Integer clusterId, String upgradeId, String commandId,
                                                         Boolean confirmed, String username);

    ServiceUpgradeStatusResponse accept(Integer clusterId, String upgradeId, Boolean confirmed, String username);

    ServiceUpgradeStatusResponse confirmRollbackStop(Integer clusterId, String upgradeId, Boolean confirmed,
                                                     String username);

    ServiceUpgradeStatusResponse confirmBackupRestored(Integer clusterId, String upgradeId, Boolean confirmed,
                                                       String backupReference, String username);

    ServiceUpgradeStatusResponse rollbackStateless(Integer clusterId, String upgradeId, Boolean confirmed,
                                                   String username);
}
