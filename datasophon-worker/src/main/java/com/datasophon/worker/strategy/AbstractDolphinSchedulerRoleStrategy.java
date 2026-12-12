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
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.PkgInstallPathUtils;

import java.io.File;
import java.sql.SQLException;
import java.util.Objects;

/** Shared lifecycle strategy for DolphinScheduler roles with schema preflight and OS process verification. */
public abstract class AbstractDolphinSchedulerRoleStrategy extends AbstractHandlerStrategy implements ServiceRoleStrategy {

    private final DsSchemaMigration schemaMigration;

    protected AbstractDolphinSchedulerRoleStrategy(String serviceName, String serviceRoleName) {
        this(serviceName, serviceRoleName, new DsSchemaMigration());
    }

    AbstractDolphinSchedulerRoleStrategy(String serviceName, String serviceRoleName, DsSchemaMigration schemaMigration) {
        super(serviceName, serviceRoleName);
        this.schemaMigration = Objects.requireNonNull(schemaMigration, "schemaMigration");
    }

    @Override
    public ExecResult handler(ServiceRoleOperateCommand command) throws SQLException, ClassNotFoundException {
        if (!DolphinSchedulerRoleStopVerifier.supports(command)) {
            return ServiceRoleStrategy.super.handler(command);
        }
        ExecResult schemaResult = verifyInstalledSchema(command);
        if (!schemaResult.getExecResult()) {
            return schemaResult;
        }
        if (isRestart(command.getCommandType())) {
            return DolphinSchedulerRoleStopVerifier.restart(command, getLogger());
        }
        return DolphinSchedulerRoleStopVerifier.start(command, getLogger());
    }

    @Override
    public ExecResult restart(ServiceRoleOperateCommand command) {
        if (!DolphinSchedulerRoleStopVerifier.supports(command)) {
            return ServiceRoleStrategy.super.restart(command);
        }
        ExecResult schemaResult = verifyInstalledSchema(command);
        if (!schemaResult.getExecResult()) {
            return schemaResult;
        }
        return DolphinSchedulerRoleStopVerifier.restart(command, getLogger());
    }

    @Override
    public ExecResult stop(ServiceRoleOperateCommand command) {
        if (!DolphinSchedulerRoleStopVerifier.supports(command)) {
            return ServiceRoleStrategy.super.stop(command);
        }
        ExecResult stopped = DolphinSchedulerRoleStopVerifier.stop(command, getLogger());
        if (stopped.getExecResult()) {
            stopped.setExecOut(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
        }
        return stopped;
    }

    @Override
    public ExecResult status(ServiceRoleOperateCommand command) {
        if (!DolphinSchedulerRoleStopVerifier.supports(command)) {
            return ServiceRoleStrategy.super.status(command);
        }
        try {
            return ServiceNodeDeployment.requiresRetainedSourceInspection(command)
                    ? DolphinSchedulerRoleStopVerifier.sourceStatus(command, getLogger())
                    : DolphinSchedulerRoleStopVerifier.status(command, getLogger());
        } catch (java.io.IOException e) {
            return ExecResult.error("Cannot verify retained source inspection scope");
        }
    }

    @Override
    public ExecResult statusOnce(ServiceRoleOperateCommand command) {
        return DolphinSchedulerRoleStopVerifier.supports(command)
                ? status(command)
                : ServiceRoleStrategy.super.statusOnce(command);
    }

    private ExecResult verifyInstalledSchema(ServiceRoleOperateCommand command) {
        String workPath = PkgInstallPathUtils.getInstallHome(command);
        return schemaMigration.verifyInstalledSchema(new File(workPath), getLogger());
    }

    private static boolean isRestart(CommandType commandType) {
        return CommandType.RESTART_SERVICE.equals(commandType)
                || CommandType.RESTART_WITH_CONFIG.equals(commandType);
    }
}
