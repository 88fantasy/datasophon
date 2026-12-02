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
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.dsupgrade.DsUpgradeMutationGuard;
import com.datasophon.common.Constants;
import com.datasophon.common.utils.Result;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.dao.mapper.ClusterServiceInstanceRoleGroupMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;

@Service("clusterServiceInstanceRoleGroupService")
public class ClusterServiceInstanceRoleGroupServiceImpl
        extends
            ServiceImpl<ClusterServiceInstanceRoleGroupMapper, ClusterServiceInstanceRoleGroup>
        implements
            ClusterServiceInstanceRoleGroupService {

    @Autowired
    private DsUpgradeMutationGuard dsUpgradeMutationGuard;

    @Autowired
    private ClusterServiceRoleInstanceMapper roleInstanceMapper;

    @Autowired
    private ClusterServiceRoleGroupConfigService roleGroupConfigService;

    private static final String DEFAULT = "default";

    @Override
    public ClusterServiceInstanceRoleGroup getDefaultRoleGroupByServiceInstanceId(
                                                                                  Integer serviceInstanceId) {
        return this.getOne(
                new QueryWrapper<ClusterServiceInstanceRoleGroup>()
                        .eq(Constants.SERVICE_INSTANCE_ID, serviceInstanceId)
                        .eq(Constants.ROLE_GROUP_TYPE, DEFAULT));
    }

    @Override
    @Transactional
    public Result saveRoleGroup(
                                Integer serviceInstanceId, Integer roleGroupId, String roleGroupName) {
        ClusterServiceInstanceEntity serviceInstance =
                dsUpgradeMutationGuard.lockMutableInstance(serviceInstanceId, "新建角色组");
        if (serviceInstance == null) {
            throw new BusinessException("服务实例不存在");
        }
        // is repeat name
        if (isRepeatRoleGroupName(serviceInstanceId, roleGroupName)) {
            return Result.error(Status.REPEAT_ROLE_GROUP_NAME.getMsg());
        }
        ClusterServiceInstanceRoleGroup roleGroup = new ClusterServiceInstanceRoleGroup();
        roleGroup.setRoleGroupType("custom");
        roleGroup.setRoleGroupName(roleGroupName);
        roleGroup.setServiceName(serviceInstance.getServiceName());
        roleGroup.setServiceInstanceId(serviceInstanceId);
        roleGroup.setClusterId(serviceInstance.getClusterId());
        roleGroup.setNeedRestart(NeedRestart.NO);
        this.save(roleGroup);
        ClusterServiceRoleGroupConfig config =
                roleGroupConfigService.getConfigByRoleGroupId(roleGroupId);
        ClusterServiceRoleGroupConfig roleGroupConfig = new ClusterServiceRoleGroupConfig();
        BeanUtils.copyProperties(config, roleGroupConfig);
        roleGroupConfig.setConfigVersion(1);
        roleGroupConfig.setId(null);
        roleGroupConfig.setRoleGroupId(roleGroup.getId());
        roleGroupConfigService.save(roleGroupConfig);
        return Result.success();
    }

    private boolean isRepeatRoleGroupName(Integer serviceInstanceId, String roleGroupName) {
        List<ClusterServiceInstanceRoleGroup> list =
                this.list(
                        new QueryWrapper<ClusterServiceInstanceRoleGroup>()
                                .eq(Constants.SERVICE_INSTANCE_ID, serviceInstanceId)
                                .eq(Constants.ROLE_GROUP_NAME, roleGroupName).last("FOR UPDATE"));
        if (list.size() > 0) {
            return true;
        }
        return false;
    }

    @Override
    @Transactional
    public Result bind(String roleInstanceIds, Integer roleGroupId) {
        String[] ids = roleInstanceIds.split(",");
        ClusterServiceInstanceRoleGroup targetGroup = requireRoleGroup(roleGroupId);
        TreeSet<Integer> instanceIds = new TreeSet<>();
        instanceIds.add(targetGroup.getServiceInstanceId());
        ArrayList<ClusterServiceRoleInstanceEntity> list = new ArrayList<>();
        for (String id : ids) {
            ClusterServiceRoleInstanceEntity roleInstanceEntity = roleInstanceMapper.selectById(id);
            if (roleInstanceEntity == null) {
                throw new BusinessException("服务角色实例不存在");
            }
            instanceIds.add(roleInstanceEntity.getServiceId());
            list.add(roleInstanceEntity);
        }
        instanceIds.forEach(id -> dsUpgradeMutationGuard.lockMutableInstance(id, "绑定角色组"));
        lockRoleGroup(targetGroup);
        for (int index = 0; index < list.size(); index++) {
            ClusterServiceRoleInstanceEntity previous = list.get(index);
            ClusterServiceRoleInstanceEntity roleInstanceEntity = roleInstanceMapper.selectOne(
                    Wrappers.<ClusterServiceRoleInstanceEntity>lambdaQuery()
                            .eq(ClusterServiceRoleInstanceEntity::getId, previous.getId()).last("FOR UPDATE"));
            if (roleInstanceEntity == null || !Objects.equals(previous.getServiceId(), roleInstanceEntity.getServiceId())) {
                throw new BusinessException("服务角色归属已变化，请刷新后重试");
            }
            if (!isSameRoleGroup(roleInstanceEntity, Arrays.asList(ids))) {
                return Result.error(Status.NEED_SAME_ROLE_GROUP.getMsg());
            }
            // 判断新角色组与原角色组配置是否相同，不相同则需标识该角色实例需要重启
            if (!isSameConfig(roleInstanceEntity.getRoleGroupId(), roleGroupId)) {
                roleInstanceEntity.setNeedRestart(NeedRestart.YES);
            }
            roleInstanceEntity.setRoleGroupId(roleGroupId);
            list.set(index, roleInstanceEntity);
        }
        roleInstanceMapper.updateById(list);
        return Result.success();
    }

    private boolean isSameRoleGroup(ClusterServiceRoleInstanceEntity roleInstanceEntity, List<String> ids) {

        List<ClusterServiceRoleInstanceEntity> roleList = roleInstanceMapper.selectList(
                Wrappers.<ClusterServiceRoleInstanceEntity>lambdaQuery()
                        .eq(ClusterServiceRoleInstanceEntity::getHostname, roleInstanceEntity.getHostname())
                        .eq(ClusterServiceRoleInstanceEntity::getServiceId, roleInstanceEntity.getServiceId()).last("FOR UPDATE"));
        List<String> listIds = roleList.stream().map(e -> e.getId().toString()).toList();
        if (ids.containsAll(listIds)) {
            return true;
        }
        return false;
    }

    private boolean isSameConfig(Integer oldRoleGroupId, Integer newRoleGroupId) {
        ClusterServiceRoleGroupConfig oldConfig = currentConfig(oldRoleGroupId);
        ClusterServiceRoleGroupConfig newConfig = currentConfig(newRoleGroupId);
        return oldConfig.getConfigJsonMd5().equals(newConfig.getConfigJsonMd5());
    }

    private ClusterServiceRoleGroupConfig currentConfig(Integer roleGroupId) {
        ClusterServiceRoleGroupConfig config = roleGroupConfigService.getOne(new QueryWrapper<ClusterServiceRoleGroupConfig>()
                .eq(Constants.ROLE_GROUP_ID, roleGroupId).orderByDesc(Constants.CONFIG_VERSION).last("LIMIT 1 FOR UPDATE"));
        if (config == null) {
            throw new BusinessException("角色组配置不存在，请刷新后重试");
        }
        return config;
    }

    @Override
    public ClusterServiceRoleGroupConfig getRoleGroupConfigByServiceId(Integer serviceInstanceId) {
        ClusterServiceInstanceRoleGroup instanceRoleGroup =
                this.getOne(
                        new QueryWrapper<ClusterServiceInstanceRoleGroup>()
                                .eq(Constants.SERVICE_INSTANCE_ID, serviceInstanceId)
                                .eq(Constants.ROLE_GROUP_TYPE, DEFAULT));
        return roleGroupConfigService.getConfigByRoleGroupId(instanceRoleGroup.getId());
    }

    @Override
    @Transactional
    public Result rename(Integer roleGroupId, String roleGroupName) {
        ClusterServiceInstanceRoleGroup roleGroup = requireRoleGroup(roleGroupId);
        dsUpgradeMutationGuard.lockMutableInstance(roleGroup.getServiceInstanceId(), "重命名角色组");
        roleGroup = lockRoleGroup(roleGroup);
        if (!roleGroup.getRoleGroupName().equals(roleGroupName)
                && isRepeatRoleGroupName(roleGroup.getServiceInstanceId(), roleGroupName)) {
            return Result.error(Status.REPEAT_ROLE_GROUP_NAME.getMsg());
        }
        roleGroup.setRoleGroupName(roleGroupName);
        this.updateById(roleGroup);
        return Result.success();
    }

    @Override
    @Transactional
    public Result deleteRoleGroup(Integer roleGroupId) {
        ClusterServiceInstanceRoleGroup roleGroup = requireRoleGroup(roleGroupId);
        dsUpgradeMutationGuard.lockMutableInstance(roleGroup.getServiceInstanceId(), "删除角色组");
        roleGroup = lockRoleGroup(roleGroup);
        if (hasRoleInstanceUse(roleGroupId)) {
            return Result.error(Status.THE_CURRENT_ROLE_GROUP_BE_USING.getMsg());
        }
        if (DEFAULT.equals(roleGroup.getRoleGroupType())) {
            return Result.error(Status.THE_CURRENT_ROLE_GROUP_IS_DEFAULT.getMsg());
        }
        this.removeById(roleGroupId);
        roleGroupConfigService.removeAllByRoleGroupId(roleGroupId);
        return Result.success();
    }

    private ClusterServiceInstanceRoleGroup requireRoleGroup(Integer roleGroupId) {
        ClusterServiceInstanceRoleGroup roleGroup = this.getById(roleGroupId);
        if (roleGroup == null) {
            throw new BusinessException("角色组不存在");
        }
        return roleGroup;
    }

    private ClusterServiceInstanceRoleGroup lockRoleGroup(ClusterServiceInstanceRoleGroup preRead) {
        ClusterServiceInstanceRoleGroup locked = this.getOne(Wrappers.<ClusterServiceInstanceRoleGroup>lambdaQuery()
                .eq(ClusterServiceInstanceRoleGroup::getId, preRead.getId()).last("FOR UPDATE"));
        if (locked == null || !Objects.equals(preRead.getServiceInstanceId(), locked.getServiceInstanceId())) {
            throw new BusinessException("角色组归属已变化，请刷新后重试");
        }
        return locked;
    }

    @Override
    public List<ClusterServiceInstanceRoleGroup> listRoleGroupByServiceInstanceId(
                                                                                  Integer serviceInstanceId) {

        return this.list(
                new QueryWrapper<ClusterServiceInstanceRoleGroup>()
                        .eq(Constants.SERVICE_INSTANCE_ID, serviceInstanceId));
    }

    @Override
    public void updateToNeedRestart(Integer roleGroupId) {
        ClusterServiceInstanceRoleGroup roleGroup = this.getById(roleGroupId);
        roleGroup.setNeedRestart(NeedRestart.YES);
        this.updateById(roleGroup);
    }

    private boolean hasRoleInstanceUse(Integer roleGroupId) {
        List<ClusterServiceRoleInstanceEntity> list =
                roleInstanceMapper.selectList(new QueryWrapper<ClusterServiceRoleInstanceEntity>()
                        .eq(Constants.ROLE_GROUP_ID, roleGroupId).last("FOR UPDATE"));
        return !list.isEmpty();
    }
}
