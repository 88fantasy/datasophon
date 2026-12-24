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

package com.datasophon.worker.strategy;

import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.PropertyUtils;
import com.datasophon.worker.handler.ServiceHandler;

import java.sql.SQLException;

public interface ServiceRoleStrategy {

    default ExecResult handler(ServiceRoleOperateCommand command) throws SQLException, ClassNotFoundException {
        ServiceHandler serviceHandler = new ServiceHandler(command.getServiceName(), command.getServiceRoleName());
        return serviceHandler.start(command.getStartRunner(), command.getStatusRunner(),
                command, command.getRunAs(), command.isCheckStatus());
    }

    default ExecResult stop(ServiceRoleOperateCommand command) {
        ServiceHandler serviceHandler = new ServiceHandler(command.getServiceName(), command.getServiceRoleName());
        if (OtelCollectorRoleStopVerifier.isSource(command)) {
            return new OtelCollectorRoleStopVerifier().stopSource(command,
                    () -> serviceHandler.execRunner(command.getStopRunner(), command.getDecompressPackageName(), command.getRunAs()));
        }
        return serviceHandler.stop(command.getStopRunner(), command.getStatusRunner(), command, command.getRunAs());
    }

    default ExecResult restart(ServiceRoleOperateCommand command) {
        ServiceHandler serviceHandler = new ServiceHandler(command.getServiceName(), command.getServiceRoleName());
        return serviceHandler.restart(command.getRestartRunner(), command);
    }

    default ExecResult status(ServiceRoleOperateCommand command) {
        if (OtelCollectorRoleStopVerifier.isSource(command) && !command.isVerifyStableHealth()) {
            return new OtelCollectorRoleStopVerifier().sourceStatus(command);
        }
        int times = Math.max(1, command.getTimes() == null ? PropertyUtils.getInt("times") : command.getTimes());
        ExecResult result = new ExecResult();
        int count = 0;
        while (count < times) {
            count++;
            result = statusOnce(command);
            if (result.getExecResult()) {
                break;
            }
            if (count < times) {
                try {
                    Thread.sleep(5_000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return ExecResult.error("Role status inspection interrupted");
                }
            }
        }
        if (count == times && !result.getExecResult() && !ServiceHandler.STOP_VERIFIED.equals(result.getExecOut())) {
            result.setExecResult(false);
            result.setExecOut(String.format("检查%s状态失败，已经达到重试次数%s",
                    command.getServiceRoleName(), times));
        }
        return result;
    }

    default ExecResult statusOnce(ServiceRoleOperateCommand command) {
        ServiceHandler serviceHandler = new ServiceHandler(command.getServiceName(), command.getServiceRoleName());
        return serviceHandler.status(command.getStatusRunner(), command);
    }
}
