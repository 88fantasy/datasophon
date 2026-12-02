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

package com.datasophon.api.service.dsupgrade;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;

import java.util.Objects;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;

import lombok.RequiredArgsConstructor;

/** Serializes public metadata writes with admission of a DS upgrade attempt. */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class DsUpgradeMutationGuard {

    private final ClusterServiceInstanceMapper serviceInstances;

    private final DsUpgradeAttemptMapper attempts;

    public ClusterServiceInstanceEntity lockMutableInstance(Integer instanceId, String operation) {
        ClusterServiceInstanceEntity instance = serviceInstances.selectByIdForUpdate(instanceId);
        if (instance != null && "DS".equalsIgnoreCase(instance.getServiceName())) {
            DsUpgradeAttemptEntity active = readActiveAttempt(instanceId);
            if (active != null) {
                throw rejected(active, operation);
            }
        }
        return instance;
    }

    public ClusterServiceInstanceEntity lockDeploymentWrite(Integer clusterId, Integer instanceId, FrameServiceEntity target,
                                                            String operation) {
        ClusterServiceInstanceEntity instance = serviceInstances.selectByIdForUpdate(instanceId);
        if (instance == null || !Objects.equals(instance.getClusterId(), clusterId)
                || !"DS".equalsIgnoreCase(instance.getServiceName()) || target == null
                || !"DS".equalsIgnoreCase(target.getServiceName()) || target.getId() == null) {
            throw new BusinessException("无法核对 DS 部署的服务实例或目标定义");
        }
        DsUpgradeAttemptEntity active = readActiveAttempt(instanceId);
        if (active == null) {
            if (instance.getServiceState() != ServiceState.WAIT_INSTALL) {
                throw new BusinessException("DS 升级前必须先提交排空与备份确认");
            }
            if (!Objects.equals(instance.getFrameServiceId(), target.getId())) {
                throw new BusinessException("DS 待安装实例与部署目标定义不一致");
            }
            return instance;
        }
        if (!Objects.equals(active.getClusterId(), clusterId)
                || !Objects.equals(active.getServiceInstanceId(), instanceId)
                || !"UPGRADE".equals(active.getOperationKind())
                || !DsUpgradePhase.PREPARED.name().equals(active.getPhase())
                || active.getCommandId() != null
                || !Objects.equals(active.getTargetFrameServiceId(), target.getId())
                || !Objects.equals(active.getTargetProgramVersion(), target.getServiceVersion())
                || !Objects.equals(active.getTargetDdlMd5(), target.getServiceJsonMd5())) {
            throw rejected(active, operation);
        }
        return instance;
    }

    private DsUpgradeAttemptEntity readActiveAttempt(Integer instanceId) {
        // Earlier role or group lookups may already have opened a repeatable-read snapshot.
        return attempts.selectOne(Wrappers.<DsUpgradeAttemptEntity>lambdaQuery()
                .select(DsUpgradeAttemptEntity::getClusterId, DsUpgradeAttemptEntity::getServiceInstanceId,
                        DsUpgradeAttemptEntity::getOperationKind, DsUpgradeAttemptEntity::getPhase,
                        DsUpgradeAttemptEntity::getCommandId, DsUpgradeAttemptEntity::getTargetFrameServiceId,
                        DsUpgradeAttemptEntity::getTargetProgramVersion, DsUpgradeAttemptEntity::getTargetDdlMd5)
                .eq(DsUpgradeAttemptEntity::getActiveServiceInstanceId, instanceId)
                .last("FOR UPDATE"));
    }

    private BusinessException rejected(DsUpgradeAttemptEntity active, String operation) {
        return new BusinessException("DS 服务升级处于 " + active.getPhase() + "，拒绝" + operation);
    }
}
