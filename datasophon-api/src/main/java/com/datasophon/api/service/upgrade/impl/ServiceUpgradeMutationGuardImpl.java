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

package com.datasophon.api.service.upgrade.impl;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.service.upgrade.ServiceUpgradeMutationGuard;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;

import org.apache.commons.lang3.StringUtils;

import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;

/** Serializes metadata/topology mutations across ALL physical services during an active upgrade attempt (SP-13). */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class ServiceUpgradeMutationGuardImpl implements ServiceUpgradeMutationGuard {

    private final ClusterServiceInstanceMapper serviceInstances;
    private final ServiceUpgradeAttemptMapper serviceAttempts;
    private final DsUpgradeAttemptMapper legacyDsAttempts;

    public ServiceUpgradeMutationGuardImpl(ClusterServiceInstanceMapper serviceInstances,
                                           ServiceUpgradeAttemptMapper serviceAttempts) {
        this(serviceInstances, serviceAttempts, null);
    }

    @Autowired
    public ServiceUpgradeMutationGuardImpl(ClusterServiceInstanceMapper serviceInstances,
                                           ServiceUpgradeAttemptMapper serviceAttempts,
                                           DsUpgradeAttemptMapper legacyDsAttempts) {
        this.serviceInstances = serviceInstances;
        this.serviceAttempts = serviceAttempts;
        this.legacyDsAttempts = legacyDsAttempts;
    }

    @Override
    public ClusterServiceInstanceEntity lockMutableInstance(Integer instanceId, String operation) {
        ClusterServiceInstanceEntity instance = serviceInstances.selectByIdForUpdate(instanceId);
        if (instance == null) {
            return null;
        }
        ServiceUpgradeAttemptEntity active = readActiveAttempt(instanceId);
        if (active != null) {
            throw rejected(active.getServiceName(), active.getPhase(), operation);
        }
        if (legacyDsAttempts != null && "DS".equalsIgnoreCase(instance.getServiceName())) {
            DsUpgradeAttemptEntity legacyActive = readLegacyActiveAttempt(instanceId);
            if (legacyActive != null) {
                throw rejected("DS", legacyActive.getPhase(), operation);
            }
        }
        return instance;
    }

    @Override
    public ClusterServiceInstanceEntity lockDeploymentWrite(Integer clusterId, Integer instanceId,
                                                            FrameServiceEntity target, String operation) {
        ClusterServiceInstanceEntity instance = serviceInstances.selectByIdForUpdate(instanceId);
        if (instance == null || !Objects.equals(instance.getClusterId(), clusterId)
                || target == null || target.getId() == null
                || !StringUtils.equalsIgnoreCase(instance.getServiceName(), target.getServiceName())) {
            throw new BusinessException("无法核对部署的服务实例或目标定义");
        }
        ServiceUpgradeAttemptEntity active = readActiveAttempt(instanceId);
        if (active == null) {
            if (instance.getServiceState() != ServiceState.WAIT_INSTALL) {
                if ("DS".equalsIgnoreCase(instance.getServiceName())) {
                    throw new BusinessException("DS 升级前必须先提交排空与备份确认");
                }
                if (!Objects.equals(instance.getFrameServiceId(), target.getId())) {
                    throw new BusinessException("服务跨版本变更必须通过升级准入流程执行");
                }
                return instance;
            }
            if (!Objects.equals(instance.getFrameServiceId(), target.getId())) {
                throw new BusinessException("待安装实例与部署目标定义不一致");
            }
            return instance;
        }
        if (!Objects.equals(active.getClusterId(), clusterId)
                || !Objects.equals(active.getServiceInstanceId(), instanceId)
                || !"UPGRADE".equals(active.getOperationKind())
                || !ServiceUpgradePhase.PREPARED.name().equals(active.getPhase())
                || active.getCommandId() != null
                || !Objects.equals(active.getTargetFrameServiceId(), target.getId())
                || !Objects.equals(active.getTargetProgramVersion(), target.getServiceVersion())
                || !Objects.equals(active.getTargetDdlMd5(), target.getServiceJsonMd5())) {
            throw rejected(active.getServiceName(), active.getPhase(), operation);
        }
        return instance;
    }

    private ServiceUpgradeAttemptEntity readActiveAttempt(Integer instanceId) {
        if (serviceAttempts == null) {
            return null;
        }
        return serviceAttempts.selectOne(Wrappers.<ServiceUpgradeAttemptEntity>lambdaQuery()
                .select(ServiceUpgradeAttemptEntity::getClusterId,
                        ServiceUpgradeAttemptEntity::getServiceInstanceId,
                        ServiceUpgradeAttemptEntity::getServiceName,
                        ServiceUpgradeAttemptEntity::getUpgradeMode,
                        ServiceUpgradeAttemptEntity::getOperationKind,
                        ServiceUpgradeAttemptEntity::getPhase,
                        ServiceUpgradeAttemptEntity::getCommandId,
                        ServiceUpgradeAttemptEntity::getTargetFrameServiceId,
                        ServiceUpgradeAttemptEntity::getTargetProgramVersion,
                        ServiceUpgradeAttemptEntity::getTargetDdlMd5)
                .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, instanceId)
                .last("FOR UPDATE"));
    }

    private DsUpgradeAttemptEntity readLegacyActiveAttempt(Integer instanceId) {
        return legacyDsAttempts.selectOne(Wrappers.<DsUpgradeAttemptEntity>lambdaQuery()
                .select(DsUpgradeAttemptEntity::getClusterId, DsUpgradeAttemptEntity::getServiceInstanceId,
                        DsUpgradeAttemptEntity::getOperationKind, DsUpgradeAttemptEntity::getPhase,
                        DsUpgradeAttemptEntity::getCommandId, DsUpgradeAttemptEntity::getTargetFrameServiceId,
                        DsUpgradeAttemptEntity::getTargetProgramVersion, DsUpgradeAttemptEntity::getTargetDdlMd5)
                .eq(DsUpgradeAttemptEntity::getActiveServiceInstanceId, instanceId)
                .last("FOR UPDATE"));
    }

    private static BusinessException rejected(String serviceName, String phase, String operation) {
        return new BusinessException(serviceName + " 服务升级处于 " + phase + "，拒绝" + operation);
    }
}
