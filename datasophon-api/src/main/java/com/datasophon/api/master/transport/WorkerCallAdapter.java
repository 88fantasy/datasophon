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

/**
 * Master → Worker 调用适配接口。
 *
 * <p>业务调用一次只委托一次，不隐式重试。命令身份随当前执行线程传递。</p>
 */
public interface WorkerCallAdapter {

    ExecResult ping(String hostname);

    ExecResult ping(String hostname, long deadlineSeconds);

    ExecResult executeCmd(String hostname, ExecuteCmdCommand cmd);

    ExecResult executeCmd(String hostname, List<String> commands);

    ExecResult executeCmdLine(String hostname, String commandLine);

    /** 巡检须保留拒绝原因、传输状态和未发送原因。 */
    RpcCallOutcome executeCmdOutcome(String hostname, List<String> commands, long deadlineSeconds);

    ExecResult getLog(String hostname, String logFile, String baseDir);

    // ─── Service Role ─────────────────────────────────────────────────────────

    ExecResult installServiceRole(String hostname, InstallServiceRoleCommand cmd);

    ExecResult configureServiceRole(String hostname, GenerateServiceConfigCommand cmd);

    /** Explicit resend only. Both identifiers must refer to the last attempt for this exact configuration. */
    ExecResult resendServiceRoleConfiguration(String hostname, GenerateServiceConfigCommand cmd, String commandId, String previousAttemptId);

    /** 核查配置回执时透传 RPC 异常，调用方需要区分超时与显式未确认。 */
    CommandReceiptReply probeReceipt(String hostname, CommandReceiptRequest request);

    InstallInspectionReply inspectRoleInstall(String hostname, InstallInspectionRequest request);

    RestartInspectionReply inspectRoleRestart(String hostname, RestartInspectionRequest request);

    ExecResult startServiceRole(String hostname, ServiceRoleOperateCommand cmd);

    ExecResult stopServiceRole(String hostname, ServiceRoleOperateCommand cmd);

    ExecResult restartServiceRole(String hostname, ServiceRoleOperateCommand cmd);

    ExecResult serviceRoleStatus(String hostname, ServiceRoleOperateCommand cmd);

    ServiceUpgradeReply executeServiceUpgrade(String hostname, ServiceUpgradeRequest request, long deadlineSeconds);

    ServiceUpgradeReply inspectServiceInstall(String hostname, GenerateServiceConfigCommand command);

    // ─── Auxiliary ───────────────────────────────────────────────────────────

    ExecResult createUnixGroup(String hostname, CreateUnixGroupCommand cmd);

    ExecResult deleteUnixGroup(String hostname, DelUnixGroupCommand cmd);

    ExecResult createUnixUser(String hostname, CreateUnixUserCommand cmd);

    ExecResult deleteUnixUser(String hostname, DelUnixUserCommand cmd);

    ExecResult operateFile(String hostname, FileOperateCommand cmd);
}
