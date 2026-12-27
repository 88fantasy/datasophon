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

package com.datasophon.api.master.service;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.utils.ServicePkgNameUtils;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.model.ArchInfo;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * Constructor-injected dispatcher for pushing single-role configuration files using the
 * instance's bound {@link FrameServiceEntity} architecture metadata.
 */
@Component
public class ServiceRoleConfigDispatcher {

    private final ServiceDefinitionResolver definitionResolver;
    private final ClusterServiceInstanceService serviceInstanceService;
    private final ClusterHostService clusterHostService;
    private final WorkerCallAdapter workerCallAdapter;

    public ServiceRoleConfigDispatcher(
                                       @Lazy ServiceDefinitionResolver definitionResolver,
                                       @Lazy ClusterServiceInstanceService serviceInstanceService,
                                       @Lazy ClusterHostService clusterHostService,
                                       @Lazy WorkerCallAdapter workerCallAdapter) {
        this.definitionResolver = definitionResolver;
        this.serviceInstanceService = serviceInstanceService;
        this.clusterHostService = clusterHostService;
        this.workerCallAdapter = workerCallAdapter;
    }

    public ExecResult configServiceRoleInstance(
                                                ClusterInfoEntity clusterInfo,
                                                Map<Generators, List<ServiceConfig>> configFileMap,
                                                ClusterServiceRoleInstanceEntity roleInstanceEntity) {
        if (clusterInfo == null || roleInstanceEntity == null) {
            throw new BusinessException("集群信息或角色实例不能为空");
        }
        ClusterServiceInstanceEntity instance = roleInstanceEntity.getServiceId() == null
                ? null
                : serviceInstanceService.getById(roleInstanceEntity.getServiceId());
        FrameServiceEntity frameServiceEntity = instance != null
                ? definitionResolver.resolveForInstance(instance)
                : definitionResolver.resolveForClusterAndService(clusterInfo.getId(), roleInstanceEntity.getServiceName());

        Map<String, ArchInfo> archInfoMap = ServicePkgNameUtils.getArchInfo(frameServiceEntity);
        ClusterHostDO hostEntity = clusterHostService.getClusterHostByHostname(roleInstanceEntity.getHostname());
        if (hostEntity == null || StringUtils.isBlank(hostEntity.getCpuArchitecture())) {
            throw new BusinessException("未找到主机架构信息：" + roleInstanceEntity.getHostname());
        }
        ServiceRoleInfo roleInfo = new ServiceRoleInfo();
        roleInfo.setArchInfoMap(archInfoMap);
        ArchInfo arch = ServicePkgNameUtils.getArchInfo(roleInfo, hostEntity.getCpuArchitecture());
        if (arch == null) {
            throw new BusinessException("未找到匹配 CPU 架构的安装包：" + hostEntity.getCpuArchitecture());
        }

        GenerateServiceConfigCommand command = new GenerateServiceConfigCommand();
        command.setClusterId(clusterInfo.getId());
        command.setServiceInstanceId(roleInstanceEntity.getServiceId());
        command.setFrameCode(clusterInfo.getClusterFrame());
        command.setMetaPath(frameServiceEntity.getMetaPath());
        command.setServiceName(roleInstanceEntity.getServiceName());
        command.setServiceRoleName(roleInstanceEntity.getServiceRoleName());
        command.setPackageName(arch.getPackageName());
        command.setDecompressPackageName(arch.getDecompressPackageName());
        ServiceInfo serviceInfo = JacksonUtils.read(frameServiceEntity.getServiceJson(), ServiceInfo.class);
        if (serviceInfo == null) {
            throw new BusinessException("服务版本定义缺少元数据，拒绝下发配置");
        }
        command.setCreateDecompressDir(serviceInfo.getCreateDecompressDir());
        if (serviceInfo.getRoles() != null) {
            serviceInfo.getRoles().stream()
                    .filter(role -> roleInstanceEntity.getServiceRoleName().equals(role.getName()))
                    .findFirst().ifPresent(role -> command.setRunAs(role.getRunAs()));
        }
        command.setCofigFileMap(copyConfigFileMap(configFileMap));
        return workerCallAdapter.configureServiceRole(roleInstanceEntity.getHostname(), command);
    }

    private Map<Generators, List<ServiceConfig>> copyConfigFileMap(Map<Generators, List<ServiceConfig>> source) {
        if (source == null || source.isEmpty()) {
            return new HashMap<>();
        }
        Map<Generators, List<ServiceConfig>> copy = new HashMap<>(source.size());
        source.forEach((k, v) -> copy.put(k, v == null ? new ArrayList<>() : new ArrayList<>(v)));
        return copy;
    }
}
