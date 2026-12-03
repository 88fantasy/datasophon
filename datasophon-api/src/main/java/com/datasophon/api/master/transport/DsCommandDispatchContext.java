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

package com.datasophon.api.master.transport;

import com.datasophon.common.command.BaseCommand;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeRequest;

import java.util.Objects;

/** Scoped to the same synchronous DAG thread that owns the DS instance execution lock. */
public final class DsCommandDispatchContext {
    private static final ThreadLocal<DsCommandIdentity> CURRENT = new ThreadLocal<>();
    private DsCommandDispatchContext() {
    }

    public static void run(DsCommandIdentity identity, Runnable execution) {
        DsCommandIdentity previous = CURRENT.get();
        if (identity == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(identity);
        }
        try {
            execution.run();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    public static DsCommandIdentity current() {
        return CURRENT.get();
    }

    static void attach(BaseCommand command) {
        validateRole(command.getServiceName(), command.getClusterId());
        command.setDsCommandIdentity(CURRENT.get());
    }

    static void attach(GenerateServiceConfigCommand command) {
        validateRole(command.getServiceName(), command.getClusterId());
        command.setDsCommandIdentity(CURRENT.get());
    }

    static DsUpgradeRequest attach(DsUpgradeRequest request) {
        DsCommandIdentity identity = CURRENT.get();
        DsUpgradeOperation operation = request.getOperation();
        if (identity == null || (operation != DsUpgradeOperation.INITIALIZE_SCHEMA && operation != DsUpgradeOperation.MIGRATE_SCHEMA
                && operation != DsUpgradeOperation.PREPARE_NODE && operation != DsUpgradeOperation.RESTORE_NODE)) {
            return request;
        }
        if (request.getClusterId() != identity.clusterId() || request.getServiceInstanceId() != identity.serviceInstanceId()
                || !Objects.equals(request.getUpgradeId(), identity.upgradeId())) {
            throw new IllegalArgumentException("DS mutation request does not match its command execution context");
        }
        return request.toBuilder().setCommandId(identity.commandId()).build();
    }

    private static void validateRole(String serviceName, Integer clusterId) {
        DsCommandIdentity identity = CURRENT.get();
        if (identity != null && (serviceName == null || serviceName.isBlank() || !Objects.equals(clusterId, identity.clusterId()))) {
            throw new IllegalArgumentException("Service role request does not match its command execution context");
        }
    }
}
