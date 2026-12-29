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

package com.datasophon.worker.grpc;

import com.datasophon.common.utils.PropertyUtils;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecuteCmdRequest;
import com.datasophon.grpc.api.FileOperateRequest;
import com.datasophon.grpc.api.GetLogRequest;
import com.datasophon.grpc.api.InstallInspectionReply;
import com.datasophon.grpc.api.InstallInspectionRequest;
import com.datasophon.grpc.api.PingRequest;
import com.datasophon.grpc.api.RestartInspectionReply;
import com.datasophon.grpc.api.RestartInspectionRequest;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;
import com.datasophon.grpc.api.UnixGroupRequest;
import com.datasophon.grpc.api.UnixUserRequest;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.grpc.stub.StreamObserver;

/** Dispatch before decoding a business payload, taking node locks or registering a configuration receipt. */
final class WorkerAdmission extends WorkerCommandServiceGrpc.WorkerCommandServiceImplBase {

    private static final Logger LOG = LoggerFactory.getLogger(WorkerAdmission.class);
    private static final String PREFIX = "datasophon.worker.admission.";
    private static final ExecResultPb OVERLOADED = ExecResultPb.newBuilder()
            .setExecutionStatus(ExecResultPb.ExecutionStatus.REJECTED)
            .setReasonCode(ExecResultPb.ReasonCode.WORKER_OVERLOADED)
            .setProbeStatus(ExecResultPb.ProbeStatus.PROBE_UNKNOWN)
            .setExecOut("WORKER_OVERLOADED").build();
    private final WorkerCommandGrpcService service;
    private final WorkerCommandPool commands;
    private final WorkerCommandPool receipts = new WorkerCommandPool("worker-receipt-", 2, 32);
    private final WorkerCommandPool revocations = new WorkerCommandPool("worker-revoke-", 1, 8);

    WorkerAdmission() {
        this(new WorkerCommandGrpcService(),
                PropertyUtils.getInt(PREFIX + "threads", Math.max(8, Runtime.getRuntime().availableProcessors() * 2)),
                PropertyUtils.getInt(PREFIX + "queue-capacity", 32));
    }

    WorkerAdmission(WorkerCommandGrpcService service, int threads, int capacity) {
        if (threads < 1 || capacity < 0) {
            throw new IllegalArgumentException(PREFIX + "threads must be positive and " + PREFIX + "queue-capacity must be nonnegative");
        }
        this.service = service;
        this.commands = new WorkerCommandPool("worker-command-", threads, capacity);
        LOG.info("Worker command admission: threads={}, queueCapacity={}", threads, capacity);
    }

    WorkerCommandPool.Snapshot snapshot() {
        return commands.snapshot();
    }

    void shutdown() {
        commands.shutdown();
        receipts.shutdown();
        revocations.shutdown();
        service.shutdown();
        LOG.info("Worker command admission stopped: {}", snapshot());
    }

    @Override
    public void ping(PingRequest request, StreamObserver<ExecResultPb> observer) {
        service.ping(request, observer);
    }

    @Override
    public void queryCommandReceipt(CommandReceiptRequest request, StreamObserver<CommandReceiptReply> observer) {
        receipts.submit(observer, CommandReceiptReply.getDefaultInstance(), reply -> service.queryCommandReceipt(request, reply));
    }

    @Override
    public void inspectRoleInstall(InstallInspectionRequest request, StreamObserver<InstallInspectionReply> observer) {
        receipts.submit(observer, InstallInspectionReply.getDefaultInstance(), reply -> service.inspectRoleInstall(request, reply));
    }

    @Override
    public void inspectRoleRestart(RestartInspectionRequest request, StreamObserver<RestartInspectionReply> observer) {
        receipts.submit(observer, RestartInspectionReply.getDefaultInstance(), reply -> service.inspectRoleRestart(request, reply));
    }

    @Override
    public void executeServiceUpgrade(ServiceUpgradeRequest request, StreamObserver<ServiceUpgradeReply> observer) {
        switch (request.getOperation()) {
            // These operations already have a single, non-queueing asynchronous executor.
            case INITIALIZE_SCHEMA, MIGRATE_SCHEMA -> service.executeServiceUpgrade(request, observer);
            default -> {
                // A revocation must not wait behind the work it fences.
                var pool = request.getOperation() == ServiceUpgradeOperation.REVOKE_COMMAND ? revocations : commands;
                var rejected = ServiceUpgradeReply.newBuilder().setResult(ServiceUpgradeResult.REJECTED)
                        .setUpgradeId(request.getUpgradeId()).setCommandId(request.getCommandId())
                        .setTargetPackageSha256(request.getTargetPackageSha256()).setDetail("WORKER_OVERLOADED").build();
                pool.submit(observer, rejected, reply -> service.executeServiceUpgrade(request, reply));
            }
        }
    }

    @Override
    public void inspectServiceInstall(ServiceRoleRequest request, StreamObserver<ServiceUpgradeReply> observer) {
        var rejected = ServiceUpgradeReply.newBuilder().setResult(ServiceUpgradeResult.REJECTED).setDetail("WORKER_OVERLOADED").build();
        commands.submit(observer, rejected, reply -> service.inspectServiceInstall(request, reply));
    }

    @Override
    public void executeCmd(ExecuteCmdRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.executeCmd(request, reply));
    }

    @Override
    public void getLog(GetLogRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.getLog(request, reply));
    }

    @Override
    public void installServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.installServiceRole(request, reply));
    }

    @Override
    public void configureServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.configureServiceRole(request, reply));
    }

    @Override
    public void startServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.startServiceRole(request, reply));
    }

    @Override
    public void stopServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.stopServiceRole(request, reply));
    }

    @Override
    public void restartServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.restartServiceRole(request, reply));
    }

    @Override
    public void serviceRoleStatus(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.serviceRoleStatus(request, reply));
    }

    @Override
    public void createUnixGroup(UnixGroupRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.createUnixGroup(request, reply));
    }

    @Override
    public void deleteUnixGroup(UnixGroupRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.deleteUnixGroup(request, reply));
    }

    @Override
    public void createUnixUser(UnixUserRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.createUnixUser(request, reply));
    }

    @Override
    public void deleteUnixUser(UnixUserRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.deleteUnixUser(request, reply));
    }

    @Override
    public void operateFile(FileOperateRequest request, StreamObserver<ExecResultPb> observer) {
        commands.submit(observer, OVERLOADED, reply -> service.operateFile(request, reply));
    }
}
