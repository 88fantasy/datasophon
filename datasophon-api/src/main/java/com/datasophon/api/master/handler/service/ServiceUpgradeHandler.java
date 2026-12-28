package com.datasophon.api.master.handler.service;

import com.datasophon.api.load.Application;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.master.recovery.CommandJournal.Reason;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.api.master.recovery.CommandSteps;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.common.Constants;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.OtelInstall;
import com.datasophon.common.enums.HookType;
import com.datasophon.common.model.ConfigFileEntry;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.dao.entity.ClusterHostDO;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import cn.hutool.core.collection.CollectionUtil;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class ServiceUpgradeHandler extends ServiceHandler {

    @Override
    public ExecResult handlerRequest(ServiceRoleInfo serviceRoleInfo) throws Exception {
        ExecResult execResult = new ExecResult();
        ClusterHostService clusterHostService = Application.getBean(ClusterHostService.class);
        ClusterHostDO hostEntity = clusterHostService.getClusterHostByHostname(serviceRoleInfo.getHostname());
        if (hostEntity == null) {
            log.error("在host {} {} {}, 未找到主机记录", serviceRoleInfo.getHostname(),
                    serviceRoleInfo.getCommandType().getCommandName(Constants.CN), serviceRoleInfo.getName());
            execResult.setExecOut("未找到主机 [" + serviceRoleInfo.getHostname() + "] 的记录，无法解析安装包架构 !");
            return execResult;
        }

        String packageName = resolvePackageName(serviceRoleInfo, hostEntity.getCpuArchitecture());
        if (packageName == null) {
            String arch = hostEntity.getCpuArchitecture();
            log.error("在host {} {} {}, 无法匹配架构{}", serviceRoleInfo.getHostname(), serviceRoleInfo.getCommandType().getCommandName(Constants.CN),
                    serviceRoleInfo.getName(), arch);
            execResult.setExecOut("未找到满足系统架构 [" + arch + "] 的安装包 !");
            return execResult;
        }
        log.info("在host {} {} {}, 使用包{}", serviceRoleInfo.getHostname(), serviceRoleInfo.getCommandType().getCommandName(Constants.CN),
                serviceRoleInfo.getName(), packageName);

        InstallServiceRoleCommand installServiceRoleCommand = buildCommand(serviceRoleInfo, packageName, hostEntity.getCpuArchitecture(),
                CommandSteps.isInstallPilot());
        log.info("开始在主机{}执行{}{}命令", serviceRoleInfo.getHostname(),
                serviceRoleInfo.getCommandType().getCommandName(Constants.CN), serviceRoleInfo.getName());
        WorkerCallAdapter adapter = Application.getBean(WorkerCallAdapter.class);
        ExecResult installResult = CommandSteps.rpc(serviceRoleInfo, Step.INSTALL, () -> adapter.installServiceRole(serviceRoleInfo.getHostname(), installServiceRoleCommand));
        return this.invokeNext(serviceRoleInfo, installResult);
    }

    /** Rebuild the exact payload from the pinned DAG role and its resolved configuration before claiming a continuation. */
    public InstallServiceRoleCommand snapshotInstall(ServiceRoleInfo role) throws IOException {
        ClusterHostDO host = Application.getBean(ClusterHostService.class).getClusterHostByHostname(role.getHostname());
        return buildCommand(role, resolvePackageName(role, host.getCpuArchitecture()), host.getCpuArchitecture(), true);
    }

    private InstallServiceRoleCommand buildCommand(ServiceRoleInfo serviceRoleInfo, String packageName, String architecture, boolean identified) throws IOException {
        InstallServiceRoleCommand installServiceRoleCommand = new InstallServiceRoleCommand();
        installServiceRoleCommand.setClusterId(serviceRoleInfo.getClusterId());
        installServiceRoleCommand.setFrameCode(serviceRoleInfo.getFrameCode());
        installServiceRoleCommand.setMetaPath(serviceRoleInfo.getMetaPath());
        installServiceRoleCommand.setServiceName(serviceRoleInfo.getParentName());
        installServiceRoleCommand.setServiceRoleName(serviceRoleInfo.getName());
        installServiceRoleCommand.setServiceRoleType(serviceRoleInfo.getRoleType());
        installServiceRoleCommand.setPackageName(packageName);
        installServiceRoleCommand.setUpgradeId(serviceRoleInfo.getUpgradeId());
        installServiceRoleCommand.setExpectedPackageSha256(serviceRoleInfo.getExpectedPackageSha256());
        installServiceRoleCommand.setDecompressPackageName(resolveDecompressPackageName(serviceRoleInfo, architecture));
        installServiceRoleCommand.setCreateDecompressDir(serviceRoleInfo.getCreateDecompressDir());
        installServiceRoleCommand.setRunAs(serviceRoleInfo.getRunAs());
        installServiceRoleCommand.setServiceRoleType(serviceRoleInfo.getRoleType());
        // This fixed download hook uses only the frame and metadata path supplied by the Worker.
        installServiceRoleCommand.setVariables(identified ? Map.of() : createVariables(serviceRoleInfo));
        installServiceRoleCommand.setHooks(serviceRoleInfo.getMatchedHooks(HookType.PRE_INSTALL, HookType.POST_INSTALL));

        if (identified) {
            var files = serviceRoleInfo.getConfigFileMap();
            if (serviceRoleInfo.getStartRunner() == null || serviceRoleInfo.getStatusRunner() == null || serviceRoleInfo.getFrameServiceId() == null
                    || files == null || !files.keySet().stream().filter(g -> "config".equals(g.getOutputDirectory()))
                            .map(g -> g.getFilename()).toList().containsAll(List.of("otelcol.yaml", "otelcol.env"))) {
                throw new CommandSteps.Pending(Reason.CONFIG_MISSING);
            }
            String snapshot = ConfigurationPayloadDigest.sha256(
                    JacksonUtils.write(Map.of("start", serviceRoleInfo.getStartRunner(), "status", serviceRoleInfo.getStatusRunner(),
                            "frameServiceId", serviceRoleInfo.getFrameServiceId())),
                    JacksonUtils.write(ConfigFileEntry.fromMap(files)));
            installServiceRoleCommand.setHostCommandId(serviceRoleInfo.getHostCommandId());
            var target = new OtelInstall(serviceRoleInfo.getServiceInstanceId(), serviceRoleInfo.getHostname(), OtelInstall.VERSION, snapshot);
            installServiceRoleCommand.setInstallTarget(target);
            if (!target.accepts(installServiceRoleCommand)) {
                throw new CommandSteps.Pending(Reason.EVIDENCE_CONFLICT);
            }
        }
        return installServiceRoleCommand;
    }

    private Map<String, String> createVariables(ServiceRoleInfo roleInfo) {
        Map<String, String> variables = new HashMap<>(GlobalVariables.getVariables(roleInfo.getClusterId()));
        if (CollectionUtil.isNotEmpty(roleInfo.getConfigFileMap())) {
            List<ServiceConfig> configs = roleInfo.getConfigFileMap().values().iterator().next();
            // 注意和ServiceConfigUtils#createMergeVariables的逻辑保持一致
            configs.forEach(config -> {
                String name = config.getOriginalName();
                // 如果存在占位符，则忽略(即不支持递归占位符)。
                if (name.contains("${") || Boolean.TRUE.equals(config.getRegister())) {
                    return;
                }
                if (config.getValue() instanceof String) {
                    variables.putIfAbsent(String.format("${%s.%s}", roleInfo.getParentName(), name), config.getValue().toString());
                    variables.putIfAbsent(String.format("${%s}", name), config.getValue().toString());
                }
            });
        }
        variables.put("${__metaPath__}", java.util.Objects.toString(roleInfo.getMetaPath(), ""));
        return variables;
    }
}
