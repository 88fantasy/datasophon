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

package com.datasophon.api.master.strategy;

import static com.datasophon.common.enums.CommandType.INSTALL_SERVICE;
import static com.datasophon.common.enums.CommandType.RESTART_SERVICE;
import static com.datasophon.common.enums.CommandType.RESTART_WITH_CONFIG;
import static com.datasophon.common.enums.CommandType.START_SERVICE;
import static com.datasophon.common.enums.CommandType.START_WITH_CONFIG;
import static com.datasophon.common.enums.CommandType.STOP_SERVICE;
import static com.datasophon.common.enums.CommandType.UPGRADE_SERVICE;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.master.handler.service.ServiceStatusHandler;
import com.datasophon.api.master.recovery.CommandJournal.Reason;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.api.master.recovery.CommandSteps;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.utils.CommonUtils;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ConfigFileEntry;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.PlaceholderUtils;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.dao.enums.ServiceRoleState;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.lang.Pair;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Executes service roles using the existing handler order and status rules. */
@Slf4j
@Component
@RequiredArgsConstructor
public class ServiceRoleExecutor {

    private static final List<CommandType> DELAY_ACTION_COMMAND_TYPES = Arrays.asList(
            INSTALL_SERVICE, UPGRADE_SERVICE, START_SERVICE, RESTART_SERVICE, START_WITH_CONFIG, RESTART_WITH_CONFIG);

    private final ClusterServiceCommandHostCommandService hostCommandService;
    private final ClusterServiceRoleInstanceService roleInstanceService;
    private final ClusterServiceRoleGroupConfigService roleGroupConfigService;

    public void execute(ServiceNode serviceNode) {
        execute(serviceNode, () -> {
        });
    }

    public void execute(ServiceNode serviceNode, Runnable executionCheck) {
        execute(serviceNode, executionCheck, false);
    }

    /** 升级状态机收口前保留主机命令为在途状态，由调用方完成成功通知或交给 DAG 失败回调。 */
    public void execute(ServiceNode serviceNode, Runnable executionCheck, boolean deferCommandResults) {
        List<Pair<String, List<ServiceRoleInfo>>> tasks = new ArrayList<>();
        if (STOP_SERVICE.equals(serviceNode.getCommandType())) {
            tasks.add(new Pair<>("worker", serviceNode.getWorkerRoles()));
            tasks.add(new Pair<>("client", serviceNode.getClientRoles()));
            tasks.add(new Pair<>("master", serviceNode.getMasterRoles()));
        } else {
            tasks.add(new Pair<>("master", serviceNode.getMasterRoles()));
            tasks.add(new Pair<>("client", serviceNode.getClientRoles()));
            tasks.add(new Pair<>("worker", serviceNode.getWorkerRoles()));
        }

        for (Pair<String, List<ServiceRoleInfo>> pair : tasks) {
            List<ServiceRoleInfo> roles = pair.getValue();
            if (CollectionUtil.isEmpty(roles)) {
                log.info("执行命令, ID:{}，{}不存在的{}角色， 无需操作",
                        serviceNode.getCommandId(), serviceNode.getServiceName(), pair.getKey());
            } else {
                log.info("执行命令, ID:{}， 准备{}{}的{}角色",
                        serviceNode.getCommandId(),
                        serviceNode.getCommandType().getCommandName(Constants.CN),
                        serviceNode.getServiceName(),
                        pair.getKey());
                doExecServiceRoles(serviceNode, roles, executionCheck, deferCommandResults);
            }
        }
    }

    public void prepareRoleInfo(ServiceRoleInfo serviceRoleInfo) {
        serviceRoleInfo.setConfigFileMap(createConfigFileMap(serviceRoleInfo));
        prepareRoleInfoWithoutConfig(serviceRoleInfo);
    }

    public void prepareRoleInfoWithoutConfig(ServiceRoleInfo serviceRoleInfo) {
        serviceRoleInfo.setEnableRangerPlugin(isEnableRangerPlugin(serviceRoleInfo));
    }

    private void doExecServiceRoles(ServiceNode serviceNode, List<ServiceRoleInfo> roles, Runnable executionCheck,
                                    boolean deferCommandResults) {
        ServiceRoleInfo currentRole = null;
        try {
            List<String> sortedRoles = getSortedRoleNames(serviceNode.getCommandType(), roles);
            Map<String, List<ServiceRoleInfo>> map = new HashMap<>();
            for (ServiceRoleInfo role : roles) {
                map.computeIfAbsent(role.getServiceRoleName(), k -> new ArrayList<>()).add(role);
            }

            ExecResult result = null;
            for (String roleName : sortedRoles) {
                List<ServiceRoleInfo> roleList = map.get(roleName);
                log.info("开始处理服务{}的命令", roleName);
                int successCount = 0;
                for (ServiceRoleInfo role : roleList) {
                    currentRole = role;
                    result = execServiceRole(role, executionCheck, deferCommandResults);
                    if (!result.isSuccess()) {
                        break;
                    }
                    successCount++;
                }

                ExecResult firstError = null;
                ExecResult lastResult = null;
                ServiceStatusHandler handler = new ServiceStatusHandler();
                handler.setQuickCheck(successCount != roleList.size());
                for (int i = 0; i < successCount; i++) {
                    ServiceRoleInfo role = roleList.get(i);
                    if (DELAY_ACTION_COMMAND_TYPES.contains(role.getCommandType())) {
                        log.info("主机{} {} {} {}成功，开始检查状态",
                                role.getHostname(), role.getCommandType().getCommandName(Constants.CN),
                                role.getParentName(), role.getName());
                        currentRole = role;
                        executionCheck.run();
                        lastResult = handler.handlerRequest(role);
                        executionCheck.run();
                        if (!lastResult.isSuccess()) {
                            log.info("主机{}, {} {}状态检查返回失败，执行返回信息为：{}",
                                    role.getHostname(), role.getParentName(), role.getName(), lastResult.getExecOut());
                            if (firstError == null) {
                                firstError = lastResult;
                            }
                        } else {
                            getCommandPostAction(role).run();
                        }
                        executionCheck.run();
                        if (!deferCommandResults) {
                            ServiceCommandUtils.handleCommandResult(role.getHostCommandId(),
                                    lastResult.getExecResult(), lastResult.getExecOut());
                            if (lastResult.isSuccess()) {
                                CommandSteps.completed(role.getHostCommandId(), Step.ROLE_RESULT);
                            }
                        }
                    }
                }
                if (firstError != null) {
                    result = firstError;
                } else if (successCount == roleList.size() && lastResult != null) {
                    result = lastResult;
                }
                if (successCount < roleList.size() || firstError != null) {
                    break;
                }
            }

            if (result == null || result.isSuccess()) {
                ServiceRoleType type = roles.getFirst().getRoleType();
                log.info("执行{}{}成功, 共{}个角色, 类型为{}",
                        serviceNode.getCommandType().getCommandName(Constants.CN),
                        serviceNode.getServiceName(), roles.size(), type.getName());
            } else {
                String message = String.format("在%s %s %s %s失败, 原因：%s",
                        currentRole.getHostname(),
                        currentRole.getCommandType().getCommandName(Constants.CN),
                        currentRole.getParentName(), currentRole.getName(), result.getExecOut());
                throw new ServiceRoleExecException(message);
            }
        } catch (CommandSteps.Pending | ServiceRoleExecException ex) {
            throw ex;
        } catch (Throwable throwable) {
            if (CommandSteps.tracking()) {
                throw new ServiceRoleExecException("Role execution failed (" + throwable.getClass().getSimpleName() + ")");
            }
            if (currentRole != null) {
                log.error("在{}{}{}失败，原因：{}, ",
                        currentRole.getHostname(),
                        currentRole.getCommandType().getCommandName(Constants.CN),
                        currentRole.getParentName(), throwable.getMessage(), throwable);
            } else {
                log.error("执行{}{}失败, 共{}个角色, 错误原因：{}",
                        serviceNode.getCommandType().getCommandName(Constants.CN),
                        serviceNode.getServiceName(), roles.size(), throwable.getMessage(), throwable);
            }
            String message = buildErrorMessage(serviceNode, throwable, currentRole);
            throw new ServiceRoleExecException(message, throwable);
        }
    }

    private static String buildErrorMessage(ServiceNode serviceNode, Throwable throwable, ServiceRoleInfo currentRole) {
        String tmpMsg = throwable instanceof NullPointerException ? "对象空指针" : throwable.getMessage();
        if (currentRole != null) {
            return String.format("在%s%s%s失败，原因：%s",
                    currentRole.getHostname(),
                    currentRole.getCommandType().getCommandName(Constants.CN), currentRole.getParentName(), tmpMsg);
        }
        return String.format("%s%s失败，原因：%s",
                serviceNode.getCommandType().getCommandName(Constants.CN), serviceNode.getServiceName(), tmpMsg);
    }

    private List<String> getSortedRoleNames(CommandType type, List<ServiceRoleInfo> roles) {
        List<SortedRole> tempRoles = roles.stream().map(SortedRole::new).collect(Collectors.toList());
        if (STOP_SERVICE.equals(type)) {
            tempRoles.sort(Comparator.comparing(SortedRole::getOrder).reversed());
        } else {
            tempRoles.sort(Comparator.comparing(SortedRole::getOrder));
        }
        List<String> sortedRoles = new ArrayList<>();
        for (SortedRole role : tempRoles) {
            if (!sortedRoles.contains(role.getServiceRoleName())) {
                sortedRoles.add(role.getServiceRoleName());
            }
        }
        return sortedRoles;
    }

    private ExecResult execServiceRole(ServiceRoleInfo serviceRoleInfo, Runnable executionCheck,
                                       boolean deferCommandResults) {
        if (!CommandSteps.isContinuingInstall()) {
            prepareRoleInfo(serviceRoleInfo);
        }
        ClusterServiceRoleInstanceEntity serviceRoleInstance = roleInstanceService.getOneServiceRole(
                serviceRoleInfo.getName(), serviceRoleInfo.getHostname(), serviceRoleInfo.getClusterId());
        if (CommandSteps.isInstallPilot() && serviceRoleInstance != null) {
            throw new CommandSteps.Pending(Reason.INSTALL_OWNERSHIP_CONFLICT);
        }
        boolean needReConfig = serviceRoleInstance == null || serviceRoleInstance.getNeedRestart() == NeedRestart.YES;

        CommandType type = serviceRoleInfo.getCommandType();
        log.info("开始{}服务{}的{}角色", type.getCommandName(Constants.CN), serviceRoleInfo.getParentName(), serviceRoleInfo.getName());

        Callable<ExecResult> operation = switch (type) {
            case INSTALL_SERVICE ->
                () -> CommandSteps.isContinuingInstall() ? ServiceLifecycleUtils.configureInstalledService(serviceRoleInfo)
                        : ServiceLifecycleUtils.startInstallService(serviceRoleInfo);
            case START_SERVICE ->
                () -> ServiceLifecycleUtils.startService(serviceRoleInfo, needReConfig);
            case START_WITH_CONFIG ->
                () -> ServiceLifecycleUtils.startService(serviceRoleInfo, true);
            case STOP_SERVICE ->
                () -> ServiceLifecycleUtils.stopService(serviceRoleInfo);
            case RESTART_SERVICE ->
                () -> ServiceLifecycleUtils.restartService(serviceRoleInfo, needReConfig);
            case RESTART_WITH_CONFIG ->
                () -> ServiceLifecycleUtils.restartService(serviceRoleInfo, true);
            case UPGRADE_SERVICE ->
                () -> ServiceLifecycleUtils.upgradeService(serviceRoleInfo);
            default -> throw new BusinessException(String.format("unknown cmd type: %s of srv %s in host %s",
                    serviceRoleInfo.getCommandType().getCommandName(Constants.CN),
                    serviceRoleInfo.getName(), serviceRoleInfo.getHostname()));
        };
        ExecResult execResult = doServiceAction(serviceRoleInfo, operation, executionCheck);

        log.info("完成{}服务{}的{}角色, 执行结果：{}, 信息：{}",
                type.getCommandName(Constants.CN), serviceRoleInfo.getParentName(), serviceRoleInfo.getName(),
                execResult.isSuccess() ? "成功" : "失败", execResult.getExecOut());

        executionCheck.run();
        boolean needTellResult = !deferCommandResults
                && (!execResult.isSuccess() || !DELAY_ACTION_COMMAND_TYPES.contains(type));
        if (needTellResult) {
            ServiceCommandUtils.handleCommandResult(serviceRoleInfo.getHostCommandId(),
                    execResult.getExecResult(), execResult.getExecOut());
            if (execResult.isSuccess()) {
                CommandSteps.completed(serviceRoleInfo.getHostCommandId(), Step.ROLE_RESULT);
            }
        } else if (!deferCommandResults) {
            ClusterServiceCommandHostCommandEntity hostCommand =
                    hostCommandService.getByHostCommandId(serviceRoleInfo.getHostCommandId());
            hostCommand.setCommandProgress(90);
            hostCommandService.updateByHostCommandId(hostCommand);
        }
        return execResult;
    }

    private Map<Generators, List<ServiceConfig>> createConfigFileMap(ServiceRoleInfo serviceRoleInfo) {
        log.info("服务{}{}创建ConfigFileMap", serviceRoleInfo.getParentName(), serviceRoleInfo.getServiceRoleName());
        ClusterServiceRoleInstanceEntity serviceRoleInstance = roleInstanceService.getOneServiceRole(
                serviceRoleInfo.getName(), serviceRoleInfo.getHostname(), serviceRoleInfo.getClusterId());

        ClusterServiceRoleGroupConfig config = null;
        if (Arrays.asList(INSTALL_SERVICE, UPGRADE_SERVICE).contains(serviceRoleInfo.getCommandType())) {
            Integer roleGroupId = CommandSteps.installGroup(serviceRoleInfo, (Integer) CacheUtils.get("UseRoleGroup_" + serviceRoleInfo.getServiceInstanceId()));
            if (roleGroupId == null) {
                throw new BusinessException("缓存已经失效，请重新安装");
            }
            config = roleGroupConfigService.getConfigByRoleGroupId(roleGroupId);
        } else if (START_WITH_CONFIG.equals(serviceRoleInfo.getCommandType())
                || RESTART_WITH_CONFIG.equals(serviceRoleInfo.getCommandType())) {
            if (serviceRoleInstance == null || serviceRoleInstance.getRoleGroupId() == null) {
                throw new BusinessException("服务角色缺少当前配置组，不能更新配置");
            }
            config = roleGroupConfigService.getConfigByRoleGroupId(serviceRoleInstance.getRoleGroupId());
        } else if (serviceRoleInstance != null && serviceRoleInstance.getNeedRestart() == NeedRestart.YES) {
            config = roleGroupConfigService.getConfigByRoleGroupId(serviceRoleInstance.getRoleGroupId());
        }

        if (config != null) {
            CommandSteps.configuration(serviceRoleInfo, config.getRoleGroupId(), config.getId());
        }
        return resolvedConfiguration(serviceRoleInfo, config);
    }

    public record RestartPlan(Integer group, Integer config, String digest) {
        public boolean configure() {
            return config != null;
        }
    }

    /** Resolve once before STOP and compare a fresh copy against that exact plan before continuing. */
    public RestartPlan prepareRestart(ServiceRoleInfo role) {
        var instance = roleInstanceService.getOneServiceRole(role.getName(), role.getHostname(), role.getClusterId());
        if (instance == null || instance.getId() == null || instance.getRoleGroupId() == null || role.getFrameServiceId() == null
                || !Objects.equals(instance.getServiceId(), role.getServiceInstanceId()) || !Objects.equals(instance.getClusterId(), role.getClusterId())
                || !role.getHostname().equals(instance.getHostname()) || !role.getName().equals(instance.getServiceRoleName())) {
            throw new CommandSteps.Pending(Reason.RESTART_OWNERSHIP_CONFLICT);
        }
        boolean configure = role.getCommandType() == RESTART_WITH_CONFIG || instance.getNeedRestart() == NeedRestart.YES;
        Integer group = instance.getRoleGroupId();
        var config = configure ? roleGroupConfigService.getConfigByRoleGroupId(group) : null;
        if (configure && (config == null || config.getId() == null || !group.equals(config.getRoleGroupId())
                || !role.getClusterId().equals(config.getClusterId()) || !role.getParentName().equals(config.getServiceName()))) {
            throw new CommandSteps.Pending(Reason.CONFIG_MISSING);
        }
        var files = resolvedConfiguration(role, config);
        if (configure && (files.size() != 2 || !files.keySet().stream().filter(g -> "config".equals(g.getOutputDirectory()))
                .map(Generators::getFilename).toList().containsAll(List.of("otelcol.yaml", "otelcol.env")))) {
            throw new CommandSteps.Pending(Reason.CONFIG_MISSING);
        }
        try {
            role.setConfigFileMap(null);
            String digest = ConfigurationPayloadDigest.sha256(JacksonUtils.write(Map.of("role", role, "instance", instance.getId(),
                    "group", group, "config", configure ? config.getId() : 0)), JacksonUtils.write(ConfigFileEntry.fromMap(files)));
            role.setConfigFileMap(files);
            prepareRoleInfoWithoutConfig(role);
            return new RestartPlan(group, configure ? config.getId() : null, digest);
        } catch (IOException missing) {
            throw new CommandSteps.Pending(Reason.CONFIG_MISSING);
        }
    }

    /** The caller already claimed the exact suffix. No recovery entry starts with STOP. */
    public void executeRestart(ServiceRoleInfo role, Step first, boolean configure) throws Exception {
        var result = switch (first) {
            case STOP -> ServiceLifecycleUtils.restartService(role, configure);
            case CONFIGURE, START -> ServiceLifecycleUtils.startService(role, first == Step.CONFIGURE);
            case CHECK -> ExecResult.success();
            default -> throw new CommandSteps.Pending(Reason.STEP_UNCONFIRMED);
        };
        if (result == null || !result.isSuccess()) {
            throw new CommandSteps.Pending(Reason.UNCONFIRMED);
        }
        var host = hostCommandService.getByHostCommandId(role.getHostCommandId());
        host.setCommandProgress(90);
        hostCommandService.updateByHostCommandId(host);
        if (!new ServiceStatusHandler().handlerRequest(role).isSuccess()) {
            throw new CommandSteps.Pending(Reason.RESTART_NOT_READY);
        }
    }

    public void finishRestart(ServiceRoleInfo role) {
        getCommandPostAction(role).run();
        ServiceCommandUtils.handleCommandResult(role.getHostCommandId(), true, Step.CHECK.name());
    }

    /** Rehydrate only the original configuration. Never fall back to a cached group after a restart. */
    public void prepareInstallContinuation(ServiceRoleInfo role, Integer group, Integer configId) {
        if (group == null || configId == null) {
            throw new CommandSteps.Pending(Reason.CONFIG_MISSING);
        }
        var config = roleGroupConfigService.getConfigByRoleGroupId(group);
        if (config == null || !Objects.equals(group, config.getRoleGroupId()) || !Objects.equals(configId, config.getId())
                || !Objects.equals(role.getClusterId(), config.getClusterId()) || !Objects.equals(role.getParentName(), config.getServiceName())) {
            throw new CommandSteps.Pending(Reason.INSTALL_CONFIG_CHANGED);
        }
        role.setConfigFileMap(resolvedConfiguration(role, config));
        prepareRoleInfoWithoutConfig(role);
    }

    private Map<Generators, List<ServiceConfig>> resolvedConfiguration(ServiceRoleInfo serviceRoleInfo, ClusterServiceRoleGroupConfig config) {
        Map<Generators, List<ServiceConfig>> configFileMap = new HashMap<>();
        if (config != null) {
            ServiceConfigUtils.generateConfigFileMap(configFileMap, config, serviceRoleInfo.getClusterId());
            Map<String, String> globalVariables = GlobalVariables.getVariables(serviceRoleInfo.getClusterId());
            for (Generators generators : configFileMap.keySet()) {
                String outputDirectory = generators.getOutputDirectory();
                generators.setOutputDirectory(PlaceholderUtils.replacePlaceholders(
                        outputDirectory, globalVariables, Constants.REGEX_VARIABLE));
            }
        }
        log.info("服务{}{}创建ConfigFileMap成功，总共需要{}个Generators",
                serviceRoleInfo.getParentName(), serviceRoleInfo.getServiceRoleName(), configFileMap.size());
        return configFileMap;
    }

    private boolean isEnableRangerPlugin(ServiceRoleInfo roleInfo) {
        if (!ServiceRoleType.MASTER.equals(roleInfo.getRoleType())) {
            return false;
        }
        Integer clusterId = roleInfo.getClusterId();
        String serviceName = roleInfo.getParentName();
        return "true".equals(GlobalVariables.getValueByService(
                clusterId, serviceName, "enable" + serviceName + "Plugin"));
    }

    private ExecResult doServiceAction(ServiceRoleInfo srvInfo, Callable<ExecResult> callable, Runnable executionCheck) {
        try {
            log.info("{} {} in host {}", srvInfo.getCommandType().getCommandName(Constants.CN),
                    srvInfo.getName(), srvInfo.getHostname());
            executionCheck.run();
            ExecResult execResult = callable.call();
            executionCheck.run();
            if (execResult.isSuccess() && !DELAY_ACTION_COMMAND_TYPES.contains(srvInfo.getCommandType())) {
                log.info("在host {} {} {} 成功, 开始执行后置逻辑",
                        srvInfo.getHostname(), srvInfo.getCommandType().getCommandName(Constants.CN), srvInfo.getName());
                getCommandPostAction(srvInfo).run();
            }
            return execResult;
        } catch (CommandSteps.Pending | com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockException e) {
            throw e;
        } catch (Exception e) {
            if (CommandSteps.tracking()) {
                return ExecResult.error("Role execution failed (" + e.getClass().getSimpleName() + ")");
            }
            log.error(e.getMessage(), e);
            String error = String.format("%s %s失败, 堆栈信息：%s",
                    srvInfo.getParentName(), srvInfo.getCommandType().getCommandName(Constants.CN),
                    CommonUtils.getExceptionMessage(e));
            return ExecResult.error(error);
        }
    }

    private Runnable getCommandPostAction(ServiceRoleInfo serviceRoleInfo) {
        return switch (serviceRoleInfo.getCommandType()) {
            case INSTALL_SERVICE, UPGRADE_SERVICE -> () -> ServiceCommandUtils.saveServiceInstallInfo(serviceRoleInfo);
            case START_SERVICE, START_WITH_CONFIG, RESTART_SERVICE, RESTART_WITH_CONFIG ->
                () -> updateServiceRoleState(serviceRoleInfo, ServiceRoleState.RUNNING);
            case STOP_SERVICE -> () -> updateServiceRoleState(serviceRoleInfo, ServiceRoleState.STOP);
            default -> throw new BusinessException(String.format("unknown cmd type: %s of srv %s in host %s",
                    serviceRoleInfo.getCommandType().getCommandName(Constants.CN),
                    serviceRoleInfo.getName(), serviceRoleInfo.getHostname()));
        };
    }

    private void updateServiceRoleState(ServiceRoleInfo role, ServiceRoleState state) {
        ServiceCommandUtils.updateServiceRoleState(role.getCommandType(), role.getName(), role.getHostname(),
                role.getClusterId(), state);
    }

    @EqualsAndHashCode(callSuper = false)
    @Data
    public static class ServiceRoleExecException extends RuntimeException {

        public ServiceRoleExecException(String message) {
            super(message);
        }

        public ServiceRoleExecException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @Data
    private static class SortedRole {
        private String serviceRoleName;
        private int order;

        private SortedRole(ServiceRoleInfo role) {
            serviceRoleName = role.getServiceRoleName();
            order = role.getSortNum() == null ? Integer.MAX_VALUE : role.getSortNum();
        }
    }
}
