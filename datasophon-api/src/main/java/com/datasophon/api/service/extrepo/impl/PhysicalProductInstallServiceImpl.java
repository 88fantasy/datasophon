package com.datasophon.api.service.extrepo.impl;

import com.datasophon.api.dag.model.DagDefinition;
import com.datasophon.api.dag.model.NodeDefinition;
import com.datasophon.api.dto.extrepo.DeploymentDTO;
import com.datasophon.api.dto.extrepo.RunDagDto;
import com.datasophon.api.dto.extrepo.ServiceRoleQueryDTO;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.exceptions.BusinessHintException;
import com.datasophon.api.master.DAGExecutor;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.ServiceInstallService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.extrepo.PhysicalProductInstallService;
import com.datasophon.api.service.extrepo.ctx.ProductCmdSrvMappingContext;
import com.datasophon.api.service.extrepo.ctx.ProductDeployDAGBuildContext;
import com.datasophon.api.service.extrepo.ctx.SimpleServiceResource;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.api.strategy.ServiceRoleStrategyContext;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServicePkgNameUtils;
import com.datasophon.api.vo.extrepo.DAGNode;
import com.datasophon.api.vo.extrepo.InstallResult;
import com.datasophon.api.vo.extrepo.ValidateResultVO;
import com.datasophon.common.Constants;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.cache.Namespace;
import com.datasophon.common.command.OtelInstall;
import com.datasophon.common.command.dag.DAGExecCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.DAG;
import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleHostMapping;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.IdUtils;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostEntity;
import com.datasophon.dao.entity.dag.NodeDefinitionEntity;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.enums.RoleType;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.enums.dag.NodeStatus;
import com.datasophon.dao.model.extrepo.DeploySrvModel;
import com.datasophon.dao.model.extrepo.DeploySrvRoleModel;
import com.datasophon.dao.model.extrepo.DeploymentModel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.bean.copier.CopyOptions;
import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.date.DatePattern;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.util.StrUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * @author zhanghuangbin
 */
@Component("physicalProductInstallService")
@Slf4j
@RequiredArgsConstructor
public class PhysicalProductInstallServiceImpl extends ProductDeployHandlerSupport implements PhysicalProductInstallService {

    private final ServiceInstallService serviceInstallService;

    private final ClusterServiceInstanceService clusterServiceInstanceService;

    private final FrameServiceRoleService frameServiceRoleService;

    private final ClusterServiceCommandHostService commandHostService;

    private final ClusterServiceCommandHostCommandService hostCommandService;

    private final ClusterServiceCommandService commandService;

    private final ClusterServiceInstanceService serviceInstanceService;

    private final ClusterServiceRoleInstanceService roleInstanceService;

    private final ClusterHostService clusterHostService;

    private final FrameServiceService frameService;

    private final ServiceUpgradeService upgradeService;

    private final DAGExecutor dagExecutor;

    @Override
    public ValidateResultVO validateDeploymentModel(DeploymentModel model, DeploymentDTO dto) {
        List<String> errors = new ArrayList<>();
        List<DeploySrvModel> apps = getTargetApps(model);

        Set<String> deployHosts = apps.stream()
                .flatMap(app -> app.getRoles().stream())
                .flatMap(role -> role.getDeployHosts().stream())
                .collect(Collectors.toSet());
        List<ClusterHostDO> hostList = clusterHostService.getHostListByClusterId(dto.getClusterId());
        Map<String, ClusterHostDO> hostMap = hostList.stream().collect(Collectors.toMap(ClusterHostDO::getHostname, a -> a, (a, b) -> a));
        deployHosts = deployHosts.stream().filter(host -> !hostMap.containsKey(host)).collect(Collectors.toSet());
        if (!deployHosts.isEmpty()) {
            errors.add(String.format("以下主机%s不存在或者无法通讯", StrUtil.join(",", deployHosts)));
        }

        ClusterInfoEntity clusterInfo = clusterInfoService.getById(dto.getClusterId());
        List<FrameServiceEntity> serviceList = frameService.getFrameServiceList(clusterInfo.getId());
        ProductDeployDAGBuildContext ctx = new ProductDeployDAGBuildContext(serviceList);
        apps.forEach(app -> {
            FrameServiceEntity entity = ctx.getSrvEntity(app);
            if (entity == null) {
                errors.add(String.format("服务%s %s不存在", app.getName(), app.getVersion()));
                return;
            }
            ClusterServiceInstanceEntity serviceInstance = clusterServiceInstanceService.getServiceInstanceByClusterIdAndServiceName(clusterInfo.getId(), entity.getServiceName());
            boolean exist = serviceInstance != null && commandService.lambdaQuery()
                    .eq(ClusterServiceCommandEntity::getServiceInstanceId, serviceInstance.getId())
                    .in(ClusterServiceCommandEntity::getCommandState, Arrays.asList(CommandState.RUNNING, CommandState.WAIT))
                    .exists();
            if (exist) {
                errors.add(String.format("服务%s %s正在执行命令，请等待命令执行完成或者取消命令", app.getName(), app.getVersion()));
            }
        });

        if (errors.isEmpty()) {
            ValidateResultVO vo = new ValidateResultVO();
            List<ValidateResultVO.DeploySrvRoleModel> roles = new ArrayList<>();
            apps.forEach(app -> {
                app.getRoles().forEach(role -> {
                    ValidateResultVO.DeploySrvRoleModel tmp = new ValidateResultVO.DeploySrvRoleModel();
                    tmp.setServiceName(app.getName());
                    tmp.setVersion(app.getVersion());
                    tmp.setRoleName(role.getName());
                    tmp.setDeployHosts(role.getDeployHosts());
                    roles.add(tmp);
                });
            });
            vo.setRoles(roles);
            return vo;
        } else {
            return new ValidateResultVO(errors);
        }
    }

    private List<DeploySrvModel> getTargetApps(DeploymentModel model) {
        return model.getApp()
                .stream()
                .filter(app -> app.getDeployType().equalsIgnoreCase("physical"))
                .toList();
    }

    @Override
    @Transactional
    public InstallResult deploy(DeploymentDTO dto) {
        DeploymentModel model = doParseDeploymentFile(dto);
        List<DeploySrvModel> apps = getTargetApps(model);
        log.debug("解析到配置\n：{}", JacksonUtils.pretty(model));
        log.info("完成解析部署VOS格式的制品文件, 需要部署VOS格式的制品{}个应用", apps.size());

        // 保存serviceRole和host的映射
        List<ServiceRoleHostMapping> hostMappings = new ArrayList<>();
        apps.stream()
                .flatMap(app -> app.getRoles().stream())
                .forEach(role -> {
                    ServiceRoleHostMapping hostMapping = new ServiceRoleHostMapping();
                    hostMapping.setHosts(role.getDeployHosts());
                    hostMapping.setServiceRole(role.getName());
                    hostMappings.add(hostMapping);
                });
        ClusterInfoEntity clusterInfo = clusterInfoService.getById(dto.getClusterId());
        List<FrameServiceEntity> serviceList = frameService.getFrameServiceList(clusterInfo.getId());
        ProductDeployDAGBuildContext ctx = new ProductDeployDAGBuildContext(serviceList);
        Map<String, FrameServiceEntity> targets = new HashMap<>();
        for (DeploySrvModel app : apps) {
            FrameServiceEntity target = ctx.getSrvEntity(app);
            if (target == null) {
                throw new BusinessException("部署目标版本不属于当前框架或不存在：" + app.getName() + " " + app.getVersion());
            }
            if (targets.putIfAbsent(app.getName(), target) != null) {
                throw new BusinessException("单次部署只能指定一个服务版本：" + app.getName());
            }
        }
        serviceInstallService.saveDeploymentRoleHostMapping(dto.getClusterId(), hostMappings, targets);
        List<DeploySrvModel> orderedApps = orderAppsByInstanceId(dto.getClusterId(), apps);
        orderedApps.forEach(app -> serviceInstallService.saveDeploymentServiceConfig(
                dto.getClusterId(), app.getName(), targets.get(app.getName()).getId()));
        log.info("保存部署VOS格式的制品配置项成功");

        List<String> commandIds = new ArrayList<>(orderedApps.size());
        orderedApps.forEach(srv -> {
            String cmdId = doGenerateInstallCmd(clusterInfo, targets.get(srv.getName()));
            commandIds.add(cmdId);
        });
        log.info("保存安装命令成功, 共需要安装{}个应用", commandIds.size());

        DAG<String, DAGNode, Integer> dag = ctx.buildDeployDAG(apps, t -> {
            DeploySrvModel srvModel = t.unwrap();
            DAGNode node = new DAGNode();
            node.setName(srvModel.getName());
            node.setVersion(srvModel.getVersion());
            return node;
        });
        String dagId = saveDAG(clusterInfo.getId(), "部署VOS格式的制品", commandIds, dag, serviceList);
        invokeCommandsAfterCommit(dagId, commandIds);
        return new InstallResult(dagId);
    }

    /**
     * 事务提交后再执行 DAG 命令（提交前 DAG 线程可能查不到本事务保存的命令）。
     * 统一模板，消除三处复制粘贴的匿名 TransactionSynchronization。
     */
    private void invokeCommandsAfterCommit(String dagId, List<String> commandIds) {
        invokeCommandsAfterCommit(dagId, false, commandIds);
    }

    private void invokeCommandsAfterCommit(String dagId, boolean restart, List<String> commandIds) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {

            @Override
            public void afterCommit() {
                invokeCommands(dagId, restart, commandIds);
            }
        });
    }

    private String doGenerateInstallCmd(ClusterInfoEntity cluster, FrameServiceEntity frameService) {
        ClusterServiceInstanceEntity serviceInstance = clusterServiceInstanceService
                .getServiceInstanceByClusterIdAndServiceName(cluster.getId(), frameService.getServiceName());
        serviceInstance = upgradeService.lockInstanceForCommand(serviceInstance);
        CommandType commandType = ServiceState.WAIT_INSTALL.equals(serviceInstance.getServiceState()) ? CommandType.INSTALL_SERVICE : CommandType.UPGRADE_SERVICE;
        if (commandType == CommandType.INSTALL_SERVICE && serviceInstance.getFrameServiceId() != null
                && !Objects.equals(serviceInstance.getFrameServiceId(), frameService.getId())) {
            throw new BusinessException("新装命令与服务实例固定的目标定义不一致");
        }
        ClusterServiceCommandEntity cmd = ServiceCommandUtils.generateCommandEntity(cluster.getId(), commandType, frameService.getServiceName());
        cmd.setServiceInstanceId(serviceInstance.getId());
        upgradeService.assertDeploymentAdmission(serviceInstance, frameService, commandType);
        commandService.save(cmd);
        upgradeService.registerDeployment(serviceInstance, frameService, commandType, cmd.getCommandId());
        log.info("保存{}{}命令成功, 命令ID:{}", commandType.getCommandName(Constants.CN), frameService.getServiceName(), cmd.getCommandId());

        @SuppressWarnings("unchecked")
        Map<String, List<String>> serviceRoleHostMap = (Map<String, List<String>>) CacheUtils.get(Namespace.of(cluster.getClusterCode(), Constants.SERVICE_ROLE_HOST_MAPPING));
        // 保存commandHost的相关数据
        List<ClusterServiceCommandHostEntity> hostEntityList = new ArrayList<>();
        List<FrameServiceRoleEntity> serviceRoleList = frameServiceRoleService.getServiceRoleList(cluster.getId(), Collections.singletonList(frameService.getId()), null);
        sortServiceRoles(serviceRoleList);
        Set<String> hostnames = new HashSet<>();
        for (FrameServiceRoleEntity serviceRole : serviceRoleList) {
            hostnames.addAll(serviceRoleHostMap.getOrDefault(serviceRole.getServiceRoleName(), new ArrayList<>(0)));
        }
        hostnames.forEach(host -> hostEntityList.add(ServiceCommandUtils.generateCommandHostEntity(cmd.getCommandId(), host)));
        commandHostService.saveBatch(hostEntityList);
        log.info("命令:{}{}保存各主机总命令信息成功,共涉及{}台主机",
                CommandType.ofCode(cmd.getCommandType()).getCommandName(Constants.CN),
                cmd.getServiceName(), hostEntityList.size());

        // 保存每一台主机每一个角色需要执行的命令
        Map<String, ClusterServiceCommandHostEntity> cache = CollectionUtil.toMap(hostEntityList, new HashMap<>(), ClusterServiceCommandHostEntity::getHostname);
        List<ClusterServiceCommandHostCommandEntity> hostCommandList = new ArrayList<>();

        // 一次查回本服务实例的全部角色实例，替代角色×主机次 getOneServiceRole 查询
        Set<String> existingRoleHosts = roleInstanceService
                .getServiceRoleInstanceListByServiceId(serviceInstance.getId())
                .stream()
                .map(ri -> ri.getServiceRoleName() + "@" + ri.getHostname())
                .collect(Collectors.toSet());

        for (FrameServiceRoleEntity serviceRole : serviceRoleList) {
            List<String> hosts = serviceRoleHostMap.get(serviceRole.getServiceRoleName());
            if (CollectionUtil.isEmpty(hosts)) {
                continue;
            }

            for (int i = 0; i < hosts.size(); i++) {
                String hostname = hosts.get(i);
                boolean exists = existingRoleHosts.contains(serviceRole.getServiceRoleName() + "@" + hostname);

                CommandType roleCmdType = exists ? CommandType.UPGRADE_SERVICE : CommandType.INSTALL_SERVICE;
                ClusterServiceCommandHostCommandEntity hostCommand = ServiceCommandUtils.generateCommandHostCommandEntity(
                        roleCmdType, cmd.getCommandId(),
                        serviceRole.getServiceRoleName(), serviceRole.getServiceRoleType(),
                        cache.get(hostname));
                hostCommand.setSort(i);
                hostCommandList.add(hostCommand);
            }
        }
        hostCommandService.saveBatch(hostCommandList);
        log.info("命令:{}{}保存各主机需要执行命令成功,共需要执行{}个命令", CommandType.ofCode(cmd.getCommandType()).getCommandName(Constants.CN),
                cmd.getServiceName(), hostCommandList.size());

        return cmd.getCommandId();
    }

    static void sortServiceRoles(List<FrameServiceRoleEntity> serviceRoleList) {
        serviceRoleList.sort(Comparator.comparing(FrameServiceRoleEntity::getSortNum,
                Comparator.nullsLast(Comparator.naturalOrder())));
    }

    private String saveDAG(Integer clusterId, String serviceActionName, List<String> commandIds, DAG<String, DAGNode, Integer> dag,
                           List<FrameServiceEntity> serviceList) {
        ClusterInfoEntity clusterInfo = clusterInfoService.getById(clusterId);

        ProductCmdSrvMappingContext context = new ProductCmdSrvMappingContext();
        context.setSrvCmd(commandService.lambdaQuery().in(ClusterServiceCommandEntity::getCommandId, commandIds).list());
        context.setCmdHost(hostCommandService.lambdaQuery().in(ClusterServiceCommandHostCommandEntity::getCommandId, commandIds).list());
        // 服务实体直接复用方法入口已查出的 serviceList，避免逐节点再查 DB
        Map<String, FrameServiceEntity> srvDefMap = CollectionUtil.toMap(serviceList, new HashMap<>(),
                srv -> srv.getServiceName() + ":" + srv.getServiceVersion());
        // 将服务依赖的dag重构成节点安装服务的dag
        Map<String, NodeDefinitionEntity> nodeMap = new HashMap<>();
        dag.getNodes().forEach((serviceName, info) -> {
            ServiceNode serviceNode = new ServiceNode();
            ClusterServiceCommandEntity cmd = context.getCmd(info.getName());
            serviceNode.setCommandId(cmd.getCommandId());
            serviceNode.setCommandType(CommandType.ofCode(cmd.getCommandType()));
            serviceNode.setServiceName(info.getName());

            FrameServiceEntity serviceEntity = srvDefMap.get(info.getName() + ":" + info.getVersion());
            List<FrameServiceRoleEntity> srvRoles = frameServiceRoleService.getAllServiceRoleList(serviceEntity.getId());
            Map<String, FrameServiceRoleEntity> srvRoleMap = CollectionUtil.toMap(srvRoles, new HashMap<>(), FrameServiceRoleEntity::getServiceRoleName);

            List<ServiceRoleInfo> masterRoles = new ArrayList<>();
            List<ServiceRoleInfo> workerRoles = new ArrayList<>();
            List<ServiceRoleInfo> clientRoles = new ArrayList<>();

            // serviceInfo 每个服务节点只解析一次（原先在内层循环里每个 hostCommand 重复解析）
            ServiceInfo serviceInfo = JacksonUtils.read(serviceEntity.getServiceJson(), ServiceInfo.class);

            List<ClusterServiceCommandHostCommandEntity> hostCommands = context.getCmdHostList(cmd.getCommandId());
            hostCommands.sort(Comparator.comparing(ClusterServiceCommandHostCommandEntity::getSort, Comparator.nullsLast(Comparator.naturalOrder())));
            ServiceUpgradeAttemptEntity operatorStop = CommandType.STOP_SERVICE.equals(CommandType.ofCode(cmd.getCommandType()))
                    ? upgradeService.operatorStopAttempt(cmd.getServiceInstanceId(), cmd.getCommandId())
                    : null;
            if (operatorStop != null) {
                List<ServiceRoleInfo> targetStopRoles = upgradeService.targetRolesForOperatorStop(operatorStop,
                        hostCommands.stream().map(hostCommand -> hostCommand.getServiceRoleName() + "@"
                                + hostCommand.getHostname()).toList());
                if (targetStopRoles.isEmpty()) {
                    throw new BusinessHintException("DS 普通停止没有固定目标角色");
                }
                Map<String, ServiceRoleInfo> targetRoleMap = targetStopRoles.stream()
                        .collect(Collectors.toMap(role -> role.getName() + "@" + role.getHostname(), role -> role));
                for (ClusterServiceCommandHostCommandEntity hostCommand : hostCommands) {
                    ServiceRoleInfo serviceRoleInfo = targetRoleMap.get(
                            hostCommand.getServiceRoleName() + "@" + hostCommand.getHostname());
                    if (serviceRoleInfo == null) {
                        throw new BusinessHintException("DS 普通停止命令与固定目标角色快照不匹配");
                    }
                    serviceRoleInfo.setClusterId(clusterInfo.getId());
                    serviceRoleInfo.setHostCommandId(hostCommand.getHostCommandId());
                    serviceRoleInfo.setParentName(cmd.getServiceName());
                    serviceRoleInfo.setCommandType(CommandType.STOP_SERVICE);
                    serviceRoleInfo.setServiceInstanceId(cmd.getServiceInstanceId());
                    if (ServiceRoleType.MASTER.equals(serviceRoleInfo.getRoleType())) {
                        masterRoles.add(serviceRoleInfo);
                    } else if (ServiceRoleType.WORKER.equals(serviceRoleInfo.getRoleType())) {
                        workerRoles.add(serviceRoleInfo);
                    } else if (ServiceRoleType.CLIENT.equals(serviceRoleInfo.getRoleType())) {
                        clientRoles.add(serviceRoleInfo);
                    }
                }
            } else {
                for (ClusterServiceCommandHostCommandEntity hostCommand : hostCommands) {
                    FrameServiceRoleEntity frameServiceRoleEntity = srvRoleMap.get(hostCommand.getServiceRoleName());

                    ServiceRoleInfo serviceRoleInfo = JacksonUtils.read(frameServiceRoleEntity.getServiceRoleJson(), ServiceRoleInfo.class);
                    serviceRoleInfo.setClusterId(clusterInfo.getId());

                    serviceRoleInfo.setHostname(hostCommand.getHostname());
                    serviceRoleInfo.setHostCommandId(hostCommand.getHostCommandId());

                    serviceRoleInfo.setParentName(cmd.getServiceName());
                    serviceRoleInfo.setCommandType(CommandType.ofCode(hostCommand.getCommandType()));
                    serviceRoleInfo.setServiceInstanceId(cmd.getServiceInstanceId());

                    serviceRoleInfo.setArchInfoMap(ServicePkgNameUtils.getArchInfo(serviceEntity));
                    serviceRoleInfo.setFrameCode(serviceEntity.getFrameCode());
                    serviceRoleInfo.setMetaPath(serviceEntity.getMetaPath());
                    serviceRoleInfo.setFrameServiceId(serviceEntity.getId());

                    serviceRoleInfo.setCreateDecompressDir(serviceInfo.getCreateDecompressDir());

                    String upgradeId = upgradeService.upgradeIdForCommand(cmd.getCommandId());
                    if (upgradeId == null && serviceNode.getCommandType() == CommandType.INSTALL_SERVICE
                            && serviceRoleInfo.getCommandType() == CommandType.INSTALL_SERVICE && hostCommands.size() == 1
                            && OtelInstall.SERVICE.equals(serviceInfo.getName()) && OtelInstall.VERSION.equals(serviceInfo.getVersion())
                            && OtelInstall.ROLE.equals(serviceRoleInfo.getName()) && OtelInstall.hasControlHook(serviceRoleInfo.getHooks())
                            && CollectionUtil.isEmpty(serviceInfo.getServiceHooks()) && serviceInfo.getUpgradePolicy() != null
                            && OtelInstall.LINK.equals(serviceInfo.getUpgradePolicy().getStableLink())
                            && Sha256Utils.isValidHex(serviceInfo.getUpgradePolicy().getPackageSha256())) {
                        serviceRoleInfo.setExpectedPackageSha256(Sha256Utils.normalizeHex(serviceInfo.getUpgradePolicy().getPackageSha256()));
                    }
                    if (upgradeId != null) {
                        serviceRoleInfo.setExpectedPackageSha256(upgradeService.packageShaForCommand(cmd.getCommandId()));
                        if (upgradeService.isUpgradeCommand(cmd.getCommandId())) {
                            serviceRoleInfo.setUpgradeId(upgradeId);
                        }
                    }

                    Optional.ofNullable(ServiceRoleStrategyContext.getServiceRoleHandler(serviceRoleInfo.getName()))
                            .ifPresent(ha -> ha.handlerServiceRoleInfo(serviceRoleInfo, hostCommand.getHostname()));

                    if (ServiceRoleType.MASTER.equals(serviceRoleInfo.getRoleType())) {
                        masterRoles.add(serviceRoleInfo);
                    } else if (ServiceRoleType.WORKER.equals(serviceRoleInfo.getRoleType())) {
                        workerRoles.add(serviceRoleInfo);
                    } else if (ServiceRoleType.CLIENT.equals(serviceRoleInfo.getRoleType())) {
                        clientRoles.add(serviceRoleInfo);
                    }
                }
            }

            serviceNode.setMasterRoles(masterRoles);
            serviceNode.setWorkerRoles(workerRoles);
            serviceNode.setClientRoles(clientRoles);
            serviceNode.setServiceHooks(serviceInfo.getServiceHooks());

            String upgradeId = upgradeService.upgradeIdForCommand(cmd.getCommandId());
            if (upgradeId != null) {
                List<ServiceRoleInfo> boundRoles = new ArrayList<>();
                boundRoles.addAll(masterRoles);
                boundRoles.addAll(workerRoles);
                boundRoles.addAll(clientRoles);
                upgradeService.bindTargetRoles(upgradeId, boundRoles);
            }

            NodeDefinitionEntity node = new NodeDefinitionEntity();
            node.setNodeName(info.getName());
            node.setNodeConfig(JacksonUtils.write(serviceNode));
            nodeMap.put(info.getName(), node);
        });

        DagDefinition definition = new DagDefinition();
        definition.setDagName(String.format("%s服务-%s", serviceActionName, DateUtil.format(new Date(), DatePattern.NORM_DATETIME_PATTERN)));

        StringBuilder sb = new StringBuilder();
        sb.append(serviceActionName).append("服务:");
        dag.getNodes().forEach((srv, n) -> sb.append(srv).append(";"));
        String desc = sb.toString();
        definition.setDescription(desc.length() > 300 ? desc.substring(0, 300) + "..." : desc);
        String dagId = dagService.saveDAG(clusterId, definition);
        dagService.saveNodes(dagId, new ArrayList<>(nodeMap.values()));

        dag.getEdges().forEach(edge -> {
            NodeDefinitionEntity start = nodeMap.get(edge.getStart());
            NodeDefinitionEntity end = nodeMap.get(edge.getEnd());
            dagService.saveEdge(dagId, start, end);
        });

        return dagId;
    }

    private void invokeCommands(String dagId, boolean restart, List<String> commandIds) {
        CompletableFuture.runAsync(() -> {
            try {
                log.info("构建DAG完成，开始执行命令");
                DAGExecCommand cmd = new DAGExecCommand();
                cmd.setDagId(dagId);
                cmd.setRestart(restart);
                dagExecutor.execDAG(cmd);
            } catch (Exception e) {
                log.error("execute dagId: {} fail, {}", dagId, e.getMessage(), e);
                transactionalUtils.doInNewTx(() -> commandIds.forEach(cmdId -> updateCommandState(cmdId, CommandState.FAILED, false)));
            }
        });
    }

    private void updateCommandState(String cmdId, CommandState state, boolean restart) {
        ClusterServiceCommandEntity cmd = commandService.getCommandById(cmdId);
        if (state == CommandState.FAILED) {
            if (Arrays.asList(CommandState.RUNNING, CommandState.WAIT).contains(cmd.getCommandState())) {
                cmd.setCommandState(state);
                cmd.setCommandProgress(100);
                commandService.updateById(cmd);
                List<String> cmdHostList = commandHostService.lambdaQuery()
                        .in(ClusterServiceCommandHostEntity::getCommandState, Arrays.asList(CommandState.WAIT, CommandState.RUNNING))
                        .eq(ClusterServiceCommandHostEntity::getCommandId, cmdId)
                        .select(ClusterServiceCommandHostEntity::getCommandHostId)
                        .list()
                        .stream()
                        .map(ClusterServiceCommandHostEntity::getCommandHostId)
                        .toList();
                if (!cmdHostList.isEmpty()) {
                    hostCommandService.lambdaUpdate()
                            .in(ClusterServiceCommandHostCommandEntity::getCommandHostId, cmdHostList)
                            .set(ClusterServiceCommandHostCommandEntity::getCommandState, state)
                            .set(ClusterServiceCommandHostCommandEntity::getCommandProgress, 100)
                            .update();
                    commandHostService.lambdaUpdate()
                            .in(ClusterServiceCommandHostEntity::getCommandHostId, cmdHostList)
                            .set(ClusterServiceCommandHostEntity::getCommandState, state)
                            .set(ClusterServiceCommandHostEntity::getCommandProgress, 100)
                            .update();
                }
            }
        }

        if (state == CommandState.RUNNING) {
            if (restart && cmd.getCommandState().equals(CommandState.SUCCESS)) {
                return;
            }
            cmd.setCommandState(state);
            cmd.setCommandProgress(0);
            commandService.updateById(cmd);
            List<String> cmdHostList = commandHostService.lambdaQuery()
                    .eq(ClusterServiceCommandHostEntity::getCommandId, cmdId)
                    .select(ClusterServiceCommandHostEntity::getCommandHostId)
                    .list()
                    .stream()
                    .map(ClusterServiceCommandHostEntity::getCommandHostId)
                    .toList();
            if (!cmdHostList.isEmpty()) {
                hostCommandService.lambdaUpdate()
                        .in(ClusterServiceCommandHostCommandEntity::getCommandHostId, cmdHostList)
                        .set(ClusterServiceCommandHostCommandEntity::getCommandState, state)
                        .set(ClusterServiceCommandHostCommandEntity::getCommandProgress, 0)
                        .update();
                commandHostService.lambdaUpdate()
                        .in(ClusterServiceCommandHostEntity::getCommandHostId, cmdHostList)
                        .set(ClusterServiceCommandHostEntity::getCommandState, state)
                        .set(ClusterServiceCommandHostEntity::getCommandProgress, 0)
                        .update();
            }
        }
    }

    @Override
    @Transactional
    public void redeploy(RunDagDto dto) {
        List<NodeDefinition> nodes = new ArrayList<>(dagService.getNodesByDagId(dto.getDagId(), true));
        nodes.sort(Comparator.comparing(this::firstReplayInstanceId, Comparator.nullsLast(Integer::compareTo)));
        List<String> commandIds = new ArrayList<>();
        for (NodeDefinition node : nodes) {
            ServiceNode serviceNode = JacksonUtils.read((String) node.getNodeConfig(), ServiceNode.class);
            upgradeService.assertReplayAdmission(serviceNode);

            if (dto.isRestart() && !node.getStatus().equals(NodeStatus.SUCCESS)) {
                List<ServiceRoleInfo> masterRoles = serviceNode.getMasterRoles();
                if (masterRoles != null) {
                    masterRoles.forEach(role -> {
                        Integer roleGroupId = (Integer) CacheUtils.get("UseRoleGroup_" + role.getServiceInstanceId());
                        if (roleGroupId == null) {
                            throw new BusinessHintException("系统已经重启，内存缓存数据已经丢失，当前任务无法恢复，请重新上传部署VOS格式的制品清单安装");
                        }
                    });
                }
            }
            commandIds.add(serviceNode.getCommandId());
        }

        for (NodeDefinition node : nodes) {
            if (dto.isRestart() && !NodeStatus.SUCCESS.equals(node.getStatus())) {
                ServiceNode serviceNode = JacksonUtils.read((String) node.getNodeConfig(), ServiceNode.class);
                if (upgradeService.findByCommandId(serviceNode.getCommandId()) == null) {
                    updateNode(node);
                }
            }
        }

        commandIds.forEach(cmd -> updateCommandState(cmd, CommandState.RUNNING, dto.isRestart()));
        invokeCommandsAfterCommit(dto.getDagId(), dto.isRestart(), commandIds);
    }

    private Integer firstReplayInstanceId(NodeDefinition node) {
        ServiceNode serviceNode = JacksonUtils.read((String) node.getNodeConfig(), ServiceNode.class);
        if (serviceNode == null) {
            return null;
        }
        for (List<ServiceRoleInfo> roles : List.of(rolesOf(serviceNode.getMasterRoles()),
                rolesOf(serviceNode.getWorkerRoles()), rolesOf(serviceNode.getClientRoles()))) {
            for (ServiceRoleInfo role : roles) {
                if (role != null && role.getServiceInstanceId() != null) {
                    return role.getServiceInstanceId();
                }
            }
        }
        return null;
    }

    private static List<ServiceRoleInfo> rolesOf(List<ServiceRoleInfo> roles) {
        return roles == null ? List.of() : roles;
    }

    /**
     * 更新节点的状态以及配置
     *
     */
    private void updateNode(NodeDefinition node) {
        ServiceNode serviceNode = JacksonUtils.read((String) node.getNodeConfig(), ServiceNode.class);
        List<ServiceRoleInfo> roleInfoList = new ArrayList<>();
        if (serviceNode.getMasterRoles() != null) {
            roleInfoList.addAll(serviceNode.getMasterRoles());
        }
        if (serviceNode.getWorkerRoles() != null) {
            roleInfoList.addAll(serviceNode.getWorkerRoles());
        }
        if (serviceNode.getClientRoles() != null) {
            roleInfoList.addAll(serviceNode.getClientRoles());
        }
        if (!roleInfoList.isEmpty()) {
            Set<Integer> pinnedIds = new HashSet<>();
            for (ServiceRoleInfo role : roleInfoList) {
                if (role.getFrameServiceId() != null) {
                    pinnedIds.add(role.getFrameServiceId());
                }
            }
            if (pinnedIds.size() > 1) {
                throw new BusinessException("同一节点的角色绑定了多个服务定义");
            }
            String frameCode = roleInfoList.get(0).getFrameCode();
            Integer clusterId = roleInfoList.get(0).getClusterId();
            ClusterServiceInstanceEntity srvInstance = serviceInstanceService.getServiceInstanceByClusterIdAndServiceName(clusterId, serviceNode.getServiceName());
            Integer pinnedFrameServiceId = pinnedIds.isEmpty() ? null : pinnedIds.iterator().next();
            if (pinnedFrameServiceId == null && srvInstance != null) {
                pinnedFrameServiceId = srvInstance.getFrameServiceId();
            }
            FrameServiceEntity serviceEntity = pinnedFrameServiceId != null
                    ? frameService.getById(pinnedFrameServiceId)
                    : frameService.getNewestDefByName(frameCode, serviceNode.getServiceName());
            if (serviceEntity == null
                    || !Objects.equals(frameCode, serviceEntity.getFrameCode())
                    || serviceEntity.getServiceName() == null
                    || !serviceEntity.getServiceName().equalsIgnoreCase(serviceNode.getServiceName())) {
                throw new BusinessException("重试节点绑定的服务定义与框架或服务名称不一致");
            }
            List<FrameServiceRoleEntity> srvRoles = frameServiceRoleService.getAllServiceRoleList(serviceEntity.getId());
            Map<String, FrameServiceRoleEntity> srvRoleMap = CollectionUtil.toMap(srvRoles, new HashMap<>(), FrameServiceRoleEntity::getServiceRoleName);
            Map<String, ClusterServiceRoleInstanceEntity> roleInstanceMap = new HashMap<>();
            if (srvInstance != null) {
                List<ClusterServiceRoleInstanceEntity> instances = roleInstanceService.getServiceRoleInstanceListByServiceId(srvInstance.getId());
                instances.forEach(instance -> {
                    roleInstanceMap.put(String.format("%s-%s", instance.getHostname(), instance.getServiceRoleName()), instance);
                });
            }

            ServiceInfo serviceDef = JacksonUtils.read(serviceEntity.getServiceJson(), ServiceInfo.class);
            CopyOptions cpOpt = CopyOptions.create().setIgnoreProperties(
                    ServiceRoleInfo::getClusterId, ServiceRoleInfo::getHostname, ServiceRoleInfo::getHostCommandId,
                    ServiceRoleInfo::getParentName, ServiceRoleInfo::getCommandType, ServiceRoleInfo::getServiceInstanceId,
                    ServiceRoleInfo::getFrameCode, ServiceRoleInfo::getRoleType);
            // 根据最新的ddl，更新配置信息
            for (ServiceRoleInfo oldOne : roleInfoList) {
                FrameServiceRoleEntity frameServiceRoleEntity = srvRoleMap.get(oldOne.getName());
                ServiceRoleInfo newOne = JacksonUtils.read(frameServiceRoleEntity.getServiceRoleJson(), ServiceRoleInfo.class);
                if (!newOne.getRoleType().equals(oldOne.getRoleType())) {
                    throw new BusinessHintException(String.format("服务%s %s的角色类型发生变更，请重新执行%s操作", serviceNode.getServiceName(),
                            oldOne.getName(), serviceNode.getCommandType().getCommandName(Constants.CN)));
                }
                if (CommandType.INSTALL_SERVICE.equals(oldOne.getCommandType())) {
                    if (roleInstanceMap.containsKey(String.format("%s-%s", oldOne.getHostname(), oldOne.getName()))) {
                        oldOne.setCommandType(CommandType.UPGRADE_SERVICE);
                    }
                }

                BeanUtil.copyProperties(newOne, oldOne, cpOpt);

                oldOne.setCreateDecompressDir(serviceDef.getCreateDecompressDir());
                oldOne.setArchInfoMap(ServicePkgNameUtils.getArchInfo(serviceEntity));
                oldOne.setMetaPath(serviceEntity.getMetaPath());
                oldOne.setFrameServiceId(serviceEntity.getId());

                Optional.ofNullable(ServiceRoleStrategyContext.getServiceRoleHandler(newOne.getName()))
                        .ifPresent(ha -> ha.handlerServiceRoleInfo(oldOne, oldOne.getHostname()));
            }
        }

        node.setStatus(NodeStatus.PENDING);
        node.setNodeConfig(JacksonUtils.write(serviceNode));
        dagService.updateNode(node);
    }

    @Override
    @Transactional
    public String generateGenericInstallCommand(Integer clusterId, List<String> serviceNames) {
        ClusterInfoEntity clusterInfo = clusterInfoService.getById(clusterId);
        List<FrameServiceEntity> serviceList = frameService.getFrameServiceList(clusterInfo.getId());
        ProductDeployDAGBuildContext ctx = new ProductDeployDAGBuildContext(serviceList);
        List<String> commandIds = new ArrayList<>(serviceNames.size());

        List<SimpleServiceResource> resources = new ArrayList<>();
        orderServiceNamesByInstanceId(clusterId, serviceNames).forEach(srv -> {
            ClusterServiceInstanceEntity instance = clusterServiceInstanceService
                    .getServiceInstanceByClusterIdAndServiceName(clusterId, srv);
            Integer boundId = instance == null ? null : instance.getFrameServiceId();
            FrameServiceEntity entity = boundId == null ? ctx.getHighestVersionSrv(srv)
                    : ctx.getMap().getOrDefault(srv, List.of()).stream()
                            .filter(definition -> boundId.equals(definition.getId())).findFirst().orElse(null);
            if (entity == null) {
                throw new BusinessException("找不到待安装服务的版本定义：" + srv);
            }
            if (instance == null || boundId == null) {
                serviceInstallService.saveServiceConfig(clusterId, srv,
                        serviceInstallService.getServiceConfigFromDdl(clusterId, srv, entity.getId()), -1, entity.getId());
            }
            resources.add(new SimpleServiceResource(entity.getServiceName(), entity.getServiceVersion()));
            commandIds.add(doGenerateInstallCmd(clusterInfo, entity));
        });

        DAG<String, DAGNode, Integer> dag = ctx.buildDeployDAG(resources, rs -> {
            SimpleServiceResource resource = rs.unwrap();
            return BeanUtil.toBean(resource, DAGNode.class);
        });
        String dagId = saveDAG(clusterId, "部署VOS格式的制品", commandIds, dag, serviceList);
        return dagId;
    }

    @Override
    @Transactional
    public String generateAndExecSrvInstCmd(Integer clusterId, CommandType commandType, List<Integer> serviceInstanceIds) {
        List<Integer> serviceFrameworkIds = new ArrayList<>();
        List<String> commandIds = new ArrayList<>();
        ascendingIds(serviceInstanceIds).forEach(instId -> {
            List<ClusterServiceRoleInstanceEntity> roleInstances = roleInstanceService.getServiceRoleInstanceListByServiceId(instId);
            if (CollectionUtil.isEmpty(roleInstances)) {
                return;
            }
            ClusterServiceInstanceEntity serviceInstance = clusterServiceInstanceService.getById(instId);
            serviceInstance = upgradeService.lockInstanceForCommand(serviceInstance);
            serviceFrameworkIds.add(serviceInstance.getFrameServiceId());

            String cmdId = doGenerateSrvInstOpCommand(serviceInstance, roleInstances, commandType);
            if (cmdId != null) {
                commandIds.add(cmdId);
            }
        });
        if (commandIds.isEmpty()) {
            return null;
        }

        ClusterInfoEntity clusterInfo = clusterInfoService.getById(clusterId);
        List<FrameServiceEntity> serviceList = frameService.getFrameServiceList(clusterInfo.getId());
        ProductDeployDAGBuildContext ctx = new ProductDeployDAGBuildContext(serviceList);
        List<SimpleServiceResource> resources = frameService.listServices(serviceFrameworkIds)
                .stream()
                .map(s -> new SimpleServiceResource(s.getServiceName(), s.getServiceVersion()))
                .toList();
        DAG<String, DAGNode, Integer> dag = ctx.buildDeployDAG(resources, t -> {
            SimpleServiceResource srvModel = t.unwrap();
            DAGNode node = new DAGNode();
            node.setName(srvModel.getName());
            node.setVersion(srvModel.getVersion());
            return node;
        });
        if (CommandType.STOP_SERVICE.equals(commandType)) {
            dag = dag.getReverseDag();
        }
        String dagId = saveDAG(clusterInfo.getId(), commandType.getCommandName(Constants.CN), commandIds, dag, serviceList);
        invokeCommandsAfterCommit(dagId, commandIds);
        return dagId;
    }

    private String doGenerateSrvInstOpCommand(ClusterServiceInstanceEntity serviceInstance, List<ClusterServiceRoleInstanceEntity> roleInstanceList, CommandType commandType) {
        ClusterServiceCommandEntity command = ServiceCommandUtils.generateCommandEntity(serviceInstance.getClusterId(), commandType, serviceInstance.getServiceName());
        command.setServiceInstanceId(serviceInstance.getId());
        upgradeService.assertCommandAdmission(serviceInstance, commandType, command.getCommandId());
        commandService.save(command);

        List<ClusterServiceCommandHostCommandEntity> hostCommands = new ArrayList<>();
        Map<String, ClusterServiceCommandHostEntity> map = new HashMap<>();
        ServiceUpgradeAttemptEntity operatorStop = upgradeService.operatorStopAttempt(
                serviceInstance.getId(), command.getCommandId());
        if (operatorStop != null) {
            List<String> selectedRoleHosts = roleInstanceList.stream()
                    .map(role -> role.getServiceRoleName() + "@" + role.getHostname())
                    .toList();
            List<ServiceRoleInfo> targetRoles = upgradeService.targetRolesForOperatorStop(
                    operatorStop, selectedRoleHosts);
            if (targetRoles.isEmpty()) {
                throw new BusinessHintException("DS 待验收停止没有固定目标角色");
            }
            for (ServiceRoleInfo role : targetRoles) {
                ClusterServiceCommandHostEntity commandHost = map.computeIfAbsent(
                        role.getHostname(), host -> ServiceCommandUtils.generateCommandHostEntity(
                                command.getCommandId(), host));
                ClusterServiceCommandHostCommandEntity hostCommand = ServiceCommandUtils.generateCommandHostCommandEntity(
                        commandType, command.getCommandId(), role.getName(),
                        RoleType.valueOf(role.getRoleType().name()), commandHost);
                hostCommand.setSort(0);
                hostCommands.add(hostCommand);
            }
            commandHostService.saveBatch(map.values());
            hostCommandService.saveBatch(hostCommands);
            return command.getCommandId();
        }
        for (ClusterServiceRoleInstanceEntity roleInstance : roleInstanceList) {
            ClusterServiceCommandHostEntity commandHost = map.computeIfAbsent(
                    roleInstance.getHostname(),
                    i -> ServiceCommandUtils.generateCommandHostEntity(command.getCommandId(), roleInstance.getHostname()));
            ClusterServiceCommandHostCommandEntity hostCommand = ServiceCommandUtils.generateCommandHostCommandEntity(commandType,
                    command.getCommandId(), roleInstance.getServiceRoleName(), roleInstance.getRoleType(), commandHost);
            hostCommand.setSort(0);
            hostCommands.add(hostCommand);
        }
        commandHostService.saveBatch(map.values());
        hostCommandService.saveBatch(hostCommands);

        return command.getCommandId();
    }

    @Override
    @Transactional
    public String generateAndExecSrvRoleCmd(Integer clusterId, CommandType commandType, Integer instId, List<Integer> roleInstIds) {
        if (Arrays.asList(CommandType.UPGRADE_SERVICE, CommandType.INSTALL_SERVICE).contains(commandType)) {
            throw new UnsupportedOperationException(String.format("command %s is not support", commandType));
        }

        List<Integer> serviceFrameworkIds = new ArrayList<>();

        List<ClusterServiceRoleInstanceEntity> roleInstances = roleInstanceService.lambdaQuery()
                .in(ClusterServiceRoleInstanceEntity::getId, roleInstIds)
                .list();
        if (CollectionUtil.isEmpty(roleInstances)) {
            return null;
        }

        ClusterServiceInstanceEntity serviceInstance = clusterServiceInstanceService.getById(instId);
        serviceInstance = upgradeService.lockInstanceForCommand(serviceInstance);
        serviceFrameworkIds.add(serviceInstance.getFrameServiceId());

        String cmdId = doGenerateSrvInstOpCommand(serviceInstance, roleInstances, commandType);

        ClusterInfoEntity clusterInfo = clusterInfoService.getById(clusterId);
        List<FrameServiceEntity> serviceList = frameService.getFrameServiceList(clusterInfo.getId());
        ProductDeployDAGBuildContext ctx = new ProductDeployDAGBuildContext(serviceList);
        List<SimpleServiceResource> resources = frameService.listServices(serviceFrameworkIds)
                .stream()
                .map(s -> new SimpleServiceResource(s.getServiceName(), s.getServiceVersion()))
                .toList();
        DAG<String, DAGNode, Integer> dag = ctx.buildDeployDAG(resources, t -> {
            SimpleServiceResource srvModel = t.unwrap();
            DAGNode node = new DAGNode();
            node.setName(srvModel.getName());
            node.setVersion(srvModel.getVersion());
            return node;
        });
        if (CommandType.STOP_SERVICE.equals(commandType)) {
            dag = dag.getReverseDag();
        }

        List<String> commandIds = Collections.singletonList(cmdId);
        String dagId = saveDAG(clusterInfo.getId(), commandType.getCommandName(Constants.CN), commandIds, dag, serviceList);
        invokeCommandsAfterCommit(dagId, commandIds);
        return dagId;
    }

    @Override
    @Transactional
    public void generateAndExecSrvRoleCommands(Integer clusterId, CommandType commandType, Map<Integer, List<Integer>> instanceIdMap) {
        for (Integer instId : ascendingIds(instanceIdMap.keySet())) {
            generateAndExecSrvRoleCmd(clusterId, commandType, instId, instanceIdMap.get(instId));
        }
    }

    private List<DeploySrvModel> orderAppsByInstanceId(Integer clusterId, List<DeploySrvModel> apps) {
        Map<String, Integer> ids = instanceIdsByName(clusterId, apps.stream().map(DeploySrvModel::getName).toList());
        List<DeploySrvModel> ordered = new ArrayList<>(apps);
        ordered.sort(Comparator.comparing(app -> ids.get(app.getName()), Comparator.nullsLast(Integer::compareTo)));
        return ordered;
    }

    private List<String> orderServiceNamesByInstanceId(Integer clusterId, List<String> serviceNames) {
        Map<String, Integer> ids = instanceIdsByName(clusterId, serviceNames);
        List<String> ordered = new ArrayList<>(serviceNames);
        ordered.sort(Comparator.comparing(name -> ids.get(name), Comparator.nullsLast(Integer::compareTo)));
        return ordered;
    }

    private Map<String, Integer> instanceIdsByName(Integer clusterId, List<String> serviceNames) {
        Map<String, Integer> ids = new HashMap<>();
        for (String name : serviceNames) {
            ClusterServiceInstanceEntity instance = clusterServiceInstanceService
                    .getServiceInstanceByClusterIdAndServiceName(clusterId, name);
            if (instance != null && instance.getId() != null) {
                ids.put(name, instance.getId());
            }
        }
        return ids;
    }

    private static List<Integer> ascendingIds(Collection<Integer> ids) {
        return ids.stream().filter(Objects::nonNull).distinct().sorted().toList();
    }

    @Override
    public List<FrameServiceEntity> listNewestByDeployment(DeploymentDTO dto) {
        DeploymentModel model = doParseDeploymentFile(dto);
        Map<String, String> preferredVersions = new HashMap<>();
        getTargetApps(model).forEach(app -> preferredVersions.putIfAbsent(app.getName(), app.getVersion()));
        List<FrameServiceEntity> list = frameService.listNewest(dto.getClusterId(), true, preferredVersions);
        list.forEach(et -> et.setSelected(preferredVersions.containsKey(et.getServiceName())));
        return list;
    }

    @Override
    public List<FrameServiceRoleEntity> getServiceRoleListByDeployment(ServiceRoleQueryDTO dto) {
        ClusterInfoEntity clusterInfo = clusterInfoService.getById(dto.getClusterId());
        List<Integer> ids = IdUtils.toIdList(dto.getServiceIds());
        List<FrameServiceRoleEntity> list = frameServiceRoleService.lambdaQuery()
                .eq(FrameServiceRoleEntity::getFrameCode, clusterInfo.getClusterFrame())
                .eq(Objects.nonNull(dto.getServiceRoleType()), FrameServiceRoleEntity::getServiceRoleType, dto.getServiceRoleType())
                .in(!ids.isEmpty(), FrameServiceRoleEntity::getServiceId, ids)
                .list();
        setHosts(list, BeanUtil.toBean(dto, DeploymentDTO.class));
        return list;
    }

    private void setHosts(List<FrameServiceRoleEntity> list, DeploymentDTO dto) {
        DeploymentModel model = doParseDeploymentFile(dto);

        Map<String, DeploySrvRoleModel> map = new HashMap<>();
        getTargetApps(model).forEach(app -> {
            app.getRoles().forEach(role -> {
                map.put(app.getName() + "_" + role.getName(), role);
            });
        });

        // 去重后一次查回服务实体，避免逐角色 getById 的 N+1 查询
        List<Integer> serviceIds = list.stream()
                .map(FrameServiceRoleEntity::getServiceId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Integer, FrameServiceEntity> srvEntityMap = serviceIds.isEmpty()
                ? new HashMap<>()
                : frameService.listByIds(serviceIds).stream()
                        .collect(Collectors.toMap(FrameServiceEntity::getId, e -> e));
        for (FrameServiceRoleEntity role : list) {
            FrameServiceEntity frameServiceEntity = srvEntityMap.get(role.getServiceId());
            if (frameServiceEntity == null) {
                continue;
            }
            DeploySrvRoleModel roleModel = map.get(frameServiceEntity.getServiceName() + "_" + role.getServiceRoleName());
            if (roleModel != null) {
                role.setHosts(roleModel.getDeployHosts());
            }
        }
    }

    @Override
    public List<FrameServiceRoleEntity> getNonMasterRoleListByDeployment(DeploymentDTO dto) {
        ClusterInfoEntity clusterInfo = clusterInfoService.getById(dto.getClusterId());
        List<Integer> ids = IdUtils.toIdList(dto.getServiceIds());
        List<FrameServiceRoleEntity> list = frameServiceRoleService.lambdaQuery()
                .eq(FrameServiceRoleEntity::getFrameCode, clusterInfo.getClusterFrame())
                .ne(FrameServiceRoleEntity::getServiceRoleType, RoleType.MASTER)
                .in(!ids.isEmpty(), FrameServiceRoleEntity::getServiceId, ids)
                .list();
        setHosts(list, dto);
        return list;
    }
}
