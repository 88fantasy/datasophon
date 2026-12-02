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

/** Lifecycle phases for generic physical-service upgrade attempts. */
public enum ServiceUpgradePhase {
    PREPARED,
    STOPPING_OLD_ROLES,
    MIGRATING_SCHEMA,
    SCHEMA_MIGRATED,
    PREPARING_NODES,
    INSTALLING_TARGET,
    CONFIGURING_TARGET,
    INITIALIZING_SCHEMA,
    VERIFYING_SCHEMA,
    STARTING_TARGET,
    AWAITING_ACCEPTANCE,
    STOPPING_OPERATOR,
    STOPPED_OPERATOR,
    SUCCEEDED,
    CANCELLED,
    FAILED,
    INDETERMINATE,
    ROLLBACK_STOPPING_TARGET,
    ROLLBACK_WAIT_BACKUP_RESTORE,
    ROLLBACK_RESTORING_NODES,
    ROLLBACK_STARTING_OLD,
    ROLLED_BACK;

    public boolean isTerminal() {
        return this == SUCCEEDED || this == ROLLED_BACK || this == CANCELLED;
    }
}
