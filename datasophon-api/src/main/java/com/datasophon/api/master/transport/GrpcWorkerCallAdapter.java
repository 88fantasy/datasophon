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

import com.datasophon.api.grpc.RpcCallOutcome;
import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.common.command.ExecuteCmdCommand;
import com.datasophon.common.command.FileOperateCommand;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.command.remote.CreateUnixGroupCommand;
import com.datasophon.common.command.remote.CreateUnixUserCommand;
import com.datasophon.common.command.remote.DelUnixGroupCommand;
import com.datasophon.common.command.remote.DelUnixUserCommand;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.InstallInspectionReply;
import com.datasophon.grpc.api.InstallInspectionRequest;
import com.datasophon.grpc.api.RestartInspectionReply;
import com.datasophon.grpc.api.RestartInspectionRequest;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;

import java.util.List;

import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * {@link WorkerCallAdapter} 的 gRPC 实现，通过 {@link WorkerCommandClient} 向 Worker 发送命令。
 * <p>
 * 标记 {@code @Primary}，所有注入 {@code WorkerCallAdapter} 的 Handler 均获取此实现。
 * </p>
 */
@Primary
@Component
public class GrpcWorkerCallAdapter implements WorkerCallAdapter {

    private final WorkerCommandClient client;

    public GrpcWorkerCallAdapter(WorkerCommandClient client) {
        this.client = client;
    }

    @Override
    public ExecResult ping(String hostname) {
        return client.ping(hostname);
    }

    @Override
    public ExecResult ping(String hostname, long deadlineSeconds) {
        return client.ping(hostname, deadlineSeconds);
    }

    @Override
    public ExecResult executeCmd(String hostname, ExecuteCmdCommand cmd) {
        if (cmd.getCommandLine() != null && !cmd.getCommandLine().isEmpty()) {
            return executeCmdLine(hostname, cmd.getCommandLine());
        }
        return executeCmd(hostname, cmd.getCommands());
    }

    @Override
    public ExecResult executeCmd(String hostname, List<String> commands) {
        return client.executeCmd(hostname, commands);
    }

    @Override
    public ExecResult executeCmdLine(String hostname, String commandLine) {
        return client.executeCmdLine(hostname, commandLine);
    }

    @Override
    public RpcCallOutcome executeCmdOutcome(String hostname, List<String> commands, long deadlineSeconds) {
        return client.executeCmdOutcome(hostname, commands, deadlineSeconds);
    }

    @Override
    public ExecResult getLog(String hostname, String logFile, String baseDir) {
        return client.getLog(hostname, logFile, baseDir);
    }

    @Override
    public ExecResult installServiceRole(String hostname, InstallServiceRoleCommand cmd) {
        DsCommandDispatchContext.attach(cmd);
        return client.installServiceRole(hostname, cmd);
    }

    @Override
    public ExecResult configureServiceRole(String hostname, GenerateServiceConfigCommand cmd) {
        DsCommandDispatchContext.attach(cmd);
        return client.configureServiceRole(hostname, cmd);
    }

    @Override
    public ExecResult resendServiceRoleConfiguration(String hostname, GenerateServiceConfigCommand cmd, String commandId, String previousAttemptId) {
        DsCommandDispatchContext.attach(cmd);
        return client.resendServiceRoleConfiguration(hostname, cmd, commandId, previousAttemptId);
    }

    @Override
    public CommandReceiptReply probeReceipt(String hostname, CommandReceiptRequest request) {
        return client.probeReceipt(hostname, request);
    }

    @Override
    public InstallInspectionReply inspectRoleInstall(String hostname, InstallInspectionRequest request) {
        return client.inspectRoleInstall(hostname, request);
    }

    @Override
    public RestartInspectionReply inspectRoleRestart(String hostname, RestartInspectionRequest request) {
        return client.inspectRoleRestart(hostname, request);
    }

    @Override
    public ExecResult startServiceRole(String hostname, ServiceRoleOperateCommand cmd) {
        DsCommandDispatchContext.attach(cmd);
        return client.startServiceRole(hostname, cmd);
    }

    @Override
    public ExecResult stopServiceRole(String hostname, ServiceRoleOperateCommand cmd) {
        DsCommandDispatchContext.attach(cmd);
        return client.stopServiceRole(hostname, cmd);
    }

    @Override
    public ExecResult restartServiceRole(String hostname, ServiceRoleOperateCommand cmd) {
        DsCommandDispatchContext.attach(cmd);
        return client.restartServiceRole(hostname, cmd);
    }

    @Override
    public ExecResult serviceRoleStatus(String hostname, ServiceRoleOperateCommand cmd) {
        return client.serviceRoleStatus(hostname, cmd);
    }

    @Override
    public ServiceUpgradeReply executeServiceUpgrade(String hostname, ServiceUpgradeRequest request, long deadlineSeconds) {
        return client.executeServiceUpgrade(hostname, DsCommandDispatchContext.attach(request), deadlineSeconds);
    }

    @Override
    public ServiceUpgradeReply inspectServiceInstall(String hostname, GenerateServiceConfigCommand command) {
        DsCommandDispatchContext.attach(command);
        return client.inspectServiceInstall(hostname, command);
    }

    // ─── Phase 3 ──────────────────────────────────────────────────────────────

    @Override
    public ExecResult createUnixGroup(String hostname, CreateUnixGroupCommand cmd) {
        return client.createUnixGroup(hostname, cmd);
    }

    @Override
    public ExecResult deleteUnixGroup(String hostname, DelUnixGroupCommand cmd) {
        return client.deleteUnixGroup(hostname, cmd);
    }

    @Override
    public ExecResult createUnixUser(String hostname, CreateUnixUserCommand cmd) {
        return client.createUnixUser(hostname, cmd);
    }

    @Override
    public ExecResult deleteUnixUser(String hostname, DelUnixUserCommand cmd) {
        return client.deleteUnixUser(hostname, cmd);
    }

    @Override
    public ExecResult operateFile(String hostname, FileOperateCommand cmd) {
        return client.operateFile(hostname, cmd);
    }
}
