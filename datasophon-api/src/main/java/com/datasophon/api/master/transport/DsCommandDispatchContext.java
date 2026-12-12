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
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeRequest;

import java.util.Objects;

/** Scoped to the synchronous execution thread that owns the service instance execution lock. */
public final class DsCommandDispatchContext {
    private enum Kind {
        DAG, RECOVERY
    }

    private record Scope(DsCommandIdentity identity, Kind kind) {
    }

    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    private DsCommandDispatchContext() {
    }

    public static void run(DsCommandIdentity identity, Runnable execution) {
        run(identity, Kind.DAG, execution);
    }

    public static void runRecovery(DsCommandIdentity identity, Runnable execution) {
        Objects.requireNonNull(identity, "recoveryIdentity");
        run(identity, Kind.RECOVERY, execution);
    }

    private static void run(DsCommandIdentity identity, Kind kind, Runnable execution) {
        Scope previous = CURRENT.get();
        if (identity == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(new Scope(identity, kind));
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
        Scope scope = CURRENT.get();
        return scope != null && scope.kind() == Kind.DAG ? scope.identity() : null;
    }

    public static DsCommandIdentity currentForWorker() {
        Scope scope = CURRENT.get();
        return scope == null ? null : scope.identity();
    }

    static void attach(BaseCommand command) {
        DsCommandIdentity identity = currentForWorker();
        if (identity == null) {
            identity = command.getDsCommandIdentity();
        }
        validateRole(command.getServiceName(), command.getClusterId(), identity);
        command.setDsCommandIdentity(identity);
    }

    static void attach(GenerateServiceConfigCommand command) {
        DsCommandIdentity identity = currentForWorker();
        if (identity == null) {
            identity = command.getDsCommandIdentity();
        }
        validateRole(command.getServiceName(), command.getClusterId(), identity);
        command.setDsCommandIdentity(identity);
    }

    static ServiceUpgradeRequest attach(ServiceUpgradeRequest request) {
        Scope scope = CURRENT.get();
        ServiceUpgradeOperation operation = request.getOperation();
        boolean attach = scope != null && (scope.kind() == Kind.DAG
                ? operation == ServiceUpgradeOperation.INITIALIZE_SCHEMA || operation == ServiceUpgradeOperation.MIGRATE_SCHEMA
                        || operation == ServiceUpgradeOperation.PREPARE_NODE || operation == ServiceUpgradeOperation.RESTORE_NODE
                : operation == ServiceUpgradeOperation.RESTORE_NODE || operation == ServiceUpgradeOperation.INSPECT_NODE
                        || operation == ServiceUpgradeOperation.INSPECT_SCHEMA || operation == ServiceUpgradeOperation.VERIFY_SCHEMA
                        || operation == ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE);
        if (!attach) {
            return request;
        }
        DsCommandIdentity identity = scope.identity();
        if (request.getClusterId() != identity.clusterId() || request.getServiceInstanceId() != identity.serviceInstanceId()
                || !Objects.equals(request.getUpgradeId(), identity.upgradeId())) {
            throw new IllegalArgumentException("DS mutation request does not match its command execution context");
        }
        return request.toBuilder().setCommandId(identity.commandId()).build();
    }

    private static void validateRole(String serviceName, Integer clusterId, DsCommandIdentity identity) {
        if (identity != null && (serviceName == null || serviceName.isBlank() || !Objects.equals(clusterId, identity.clusterId()))) {
            throw new IllegalArgumentException("Service role request does not match its command execution context");
        }
    }
}
