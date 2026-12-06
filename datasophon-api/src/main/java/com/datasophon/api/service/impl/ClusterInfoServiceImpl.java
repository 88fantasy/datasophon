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

package com.datasophon.api.service.impl;

import com.datasophon.api.enums.Status;
import com.datasophon.api.exceptions.BusinessHintException;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.master.service.ClusterDeleteService;
import com.datasophon.api.service.AlertGroupService;
import com.datasophon.api.service.ClusterAlertGroupMapService;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterNodeLabelService;
import com.datasophon.api.service.ClusterQueueCapacityService;
import com.datasophon.api.service.ClusterRackService;
import com.datasophon.api.service.ClusterRoleUserService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterYarnSchedulerService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.instance.K8sServiceInstanceService;
import com.datasophon.api.service.upgrade.ServiceUpgradeMutationGuard;
import com.datasophon.api.utils.PackageUtils;
import com.datasophon.api.utils.SecurityUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.dao.entity.AlertGroupEntity;
import com.datasophon.dao.entity.ClusterAlertGroupMap;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.FrameInfoEntity;
import com.datasophon.dao.entity.UserInfoEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ClusterState;
import com.datasophon.dao.enums.ManageMode;
import com.datasophon.dao.mapper.ClusterInfoMapper;

import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service("clusterInfoService")
@Transactional
public class ClusterInfoServiceImpl extends ServiceImpl<ClusterInfoMapper, ClusterInfoEntity>
        implements
            ClusterInfoService {

    @Autowired
    private ClusterInfoMapper clusterInfoMapper;

    @Autowired
    private ClusterRoleUserService clusterUserService;

    @Autowired
    private AlertGroupService alertGroupService;

    @Autowired
    private ClusterAlertGroupMapService groupMapService;

    @Autowired
    private ClusterYarnSchedulerService yarnSchedulerService;

    @Autowired
    private ClusterNodeLabelService nodeLabelService;

    @Autowired
    private ClusterQueueCapacityService queueCapacityService;

    @Autowired
    private ClusterRackService rackService;

    @Autowired
    private ClusterServiceInstanceService clusterServiceInstanceService;

    @Autowired
    private ServiceUpgradeMutationGuard serviceUpgradeMutationGuard;

    @Autowired
    private K8sServiceInstanceService k8sServiceInstanceService;

    @Autowired
    private ClusterDeleteService clusterDeleteService;

    @Autowired
    private FrameInfoService frameInfoService;

    @Override
    public ClusterInfoEntity getClusterByClusterCode(String clusterCode) {
        return clusterInfoMapper.getClusterByClusterCode(clusterCode);
    }

    @Override
    public ClusterInfoEntity saveCluster(ClusterInfoEntity clusterInfo) {
        if (ManageMode.IMPORTED.equals(clusterInfo.getManageMode())
                && !ClusterArchType.k8s.equals(clusterInfo.getArchType())) {
            throw new BusinessHintException("IMPORTED 管理模式仅支持 K8s 集群");
        }
        // 幂等回填：若 clusterFrame 为空但 frameId 存在，从框架表解析 clusterFrame/frameVersion。
        // 同时覆盖 v1（ClusterInfoController）和 v2（ClusterV2Controller）两个入口，根治同源 null bug。
        if ((clusterInfo.getClusterFrame() == null || clusterInfo.getClusterFrame().isEmpty())
                && clusterInfo.getFrameId() != null) {
            FrameInfoEntity frame = frameInfoService.getById(clusterInfo.getFrameId());
            if (frame == null) {
                throw new BusinessHintException("框架不存在: id=" + clusterInfo.getFrameId());
            }
            clusterInfo.setClusterFrame(frame.getFrameCode());
            clusterInfo.setFrameVersion(frame.getFrameVersion());
        }
        if (getBaseMapper().isDuplicate(clusterInfo, ClusterInfoEntity::getClusterCode)) {
            throw new BusinessHintException(Status.CLUSTER_CODE_EXISTS.getMsg());
        }
        clusterInfo.setCreateTime(new Date());
        clusterInfo.setCreateBy(SecurityUtils.getAuthUser().getUsername());
        clusterInfo.setClusterState(ClusterState.NEED_CONFIG);
        save(clusterInfo);

        if (ClusterArchType.physical.equals(clusterInfo.getArchType())) {
            List<AlertGroupEntity> alertGroupList = alertGroupService.list();
            for (AlertGroupEntity alertGroupEntity : alertGroupList) {
                ClusterAlertGroupMap alertGroupMap = new ClusterAlertGroupMap();
                alertGroupMap.setAlertGroupId(alertGroupEntity.getId());
                alertGroupMap.setClusterId(clusterInfo.getId());
                groupMapService.save(alertGroupMap);
            }

            yarnSchedulerService.createDefaultYarnScheduler(clusterInfo.getId());

            nodeLabelService.createDefaultNodeLabel(clusterInfo.getId());

            queueCapacityService.createDefaultQueue(clusterInfo.getId());

            rackService.createDefaultRack(clusterInfo.getId());

            putClusterVariable(clusterInfo);
        }

        return clusterInfo;

    }

    private void putClusterVariable(ClusterInfoEntity clusterInfo) {
        ConcurrentHashMap<String, String> globalVariables = GlobalVariables.genDefaultGlobalVariables();
        globalVariables.put(GlobalVariables.surroundKey("HADOOP_HOME"),
                Constants.INSTALL_PATH + Constants.SLASH + PackageUtils.getServiceDcPackageName(clusterInfo.getClusterFrame(), "HDFS"));
        globalVariables.put(GlobalVariables.surroundKey(GlobalVariables.CLUSTER_CODE), clusterInfo.getClusterFrame());
        GlobalVariables.put(clusterInfo.getId(), globalVariables);
    }

    @Override
    public List<ClusterInfoEntity> getClusterList() {
        List<ClusterInfoEntity> list = this.list();
        for (ClusterInfoEntity clusterInfoEntity : list) {
            List<UserInfoEntity> userList = clusterUserService.getAllClusterManagerByClusterId(clusterInfoEntity.getId());
            clusterInfoEntity.setClusterManagerList(userList);
            clusterInfoEntity.setClusterStateCode(clusterInfoEntity.getClusterState().getValue());
        }
        return list;
    }

    @Override
    public List<ClusterInfoEntity> runningClusterList() {
        return lambdaQuery().eq(ClusterInfoEntity::getClusterState, ClusterState.RUNNING).list();
    }

    @Override
    public List<ClusterInfoEntity> getReadyClusterList() {
        return lambdaQuery()
                .notIn(ClusterInfoEntity::getClusterState, Arrays.asList(ClusterState.NEED_CONFIG, ClusterState.DELETING))
                .list();
    }

    @Override
    public void updateClusterState(Integer clusterId, Integer clusterState) {
        ClusterState state = ClusterState.of(clusterState);
        if (state == null) {
            throw new BusinessHintException("未知状态");
        }
        ClusterInfoEntity clusterInfo = baseMapper.selectByIdForUpdate(clusterId);
        if (clusterInfo == null || ClusterState.DELETING.equals(clusterInfo.getClusterState())) {
            return;
        }
        clusterInfo.setClusterState(state);
        this.updateById(clusterInfo);
    }

    @Override
    public List<ClusterInfoEntity> getClusterByFrameCode(String frameCode) {
        return this.list(new QueryWrapper<ClusterInfoEntity>().eq(Constants.CLUSTER_FRAME, frameCode));
    }

    @Override
    public void updateCluster(ClusterInfoEntity clusterInfo) {
        ClusterInfoEntity db = baseMapper.selectByIdForUpdate(clusterInfo.getId());
        if (db == null) {
            throw new BusinessHintException("对象空指针");
        }
        if (getBaseMapper().isDuplicate(clusterInfo, ClusterInfoEntity::getClusterCode)) {
            throw new BusinessHintException(Status.CLUSTER_CODE_EXISTS.getMsg());
        }
        if (db.getClusterCode().equals(clusterInfo.getClusterCode())) {
            CacheUtils.removeKey(db.getClusterCode() + Constants.HOST_MAP);
        }
        clusterInfo.setClusterStateCode(db.getClusterState().getValue());
        db.setClusterCode(clusterInfo.getClusterCode());
        db.setClusterName(clusterInfo.getClusterName());
        updateById(db);
    }

    @Override
    public void deleteCluster(Integer clusterId) {
        ClusterInfoEntity clusterInfo = baseMapper.selectByIdForUpdate(clusterId);
        if (clusterInfo == null) {
            return;
        }
        if (ClusterState.DELETING.equals(clusterInfo.getClusterState())) {
            throw new BusinessHintException("集群已经在删除中，不能重复删除");
        }

        if (ClusterArchType.physical.equals(clusterInfo.getArchType())) {
            boolean canDelete = false;
            List<ClusterServiceInstanceEntity> serviceInstanceList = List.of();
            if (ClusterState.STOP.equals(clusterInfo.getClusterState())) {
                serviceInstanceList = clusterServiceInstanceService.listAll(clusterId);
                canDelete = serviceInstanceList.stream()
                        .noneMatch(instance -> clusterServiceInstanceService.hasRunningRoleInstance(instance.getId()));
            }
            if (!canDelete) {
                throw new BusinessHintException(String.format("集群%s存在正在运行的实例，不能删除。请先停止所有的实例", clusterInfo.getClusterName()));
            }
            serviceInstanceList.stream()
                    .sorted(Comparator.comparing(ClusterServiceInstanceEntity::getId, Comparator.nullsLast(Integer::compareTo)))
                    .forEach(instance -> serviceUpgradeMutationGuard.lockMutableInstance(instance.getId(), "删除集群"));
        } else {
            // 接管（IMPORTED）集群的服务实例按定义就是在运行的，且平台刻意不允许停它们
            // （只读接管承诺，见 ClusterDeleteService#deleteCluster 对应分支的注释）；
            // 这里跳过 running-instance 前置检查，否则用户会被卡在无法满足的条件里。
            // 删除动作本身（ClusterDeleteService#deleteK8sClusterComponents）只清理平台侧
            // 元数据，不会向被接管集群下发任何停止/卸载动作。
            if (!ManageMode.IMPORTED.equals(clusterInfo.getManageMode())
                    && !ClusterState.NEED_CONFIG.equals(clusterInfo.getClusterState())) {
                boolean canDelete = !k8sServiceInstanceService.hasRunningInstance(clusterId);
                if (!canDelete) {
                    throw new BusinessHintException(String.format("集群%s存在正在运行的实例，不能删除。请先停止所有的实例", clusterInfo.getClusterName()));
                }
            }
        }
        clusterInfo.setClusterState(ClusterState.DELETING);
        this.updateById(clusterInfo);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                clusterDeleteService.deleteCluster(clusterId);
            }
        });
    }

}
