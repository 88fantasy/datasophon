package com.datasophon.api.service.log.impl;

import com.datasophon.api.dto.log.ServiceRoleLogQueryDTO;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.log.PhysicalProductService;
import com.datasophon.common.Constants;
import com.datasophon.common.command.GetLogCommand;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.PkgInstallPathUtils;
import com.datasophon.common.utils.PlaceholderUtils;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.enums.RoleType;

import org.apache.commons.lang3.StringUtils;

import java.util.Collections;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.alibaba.fastjson2.JSONObject;

import cn.hutool.core.util.StrUtil;
import lombok.extern.slf4j.Slf4j;

/**
 * 物理制品日志服务
 * @author zhanghuangbin
 */
@Slf4j
@Service("physicalProductService")
public class PhysicalProductServiceImpl implements PhysicalProductService {

    @Autowired
    private ClusterInfoService clusterInfoService;

    @Autowired
    private FrameServiceRoleService frameServiceRoleService;

    @Autowired
    private ClusterServiceInstanceService serviceInstanceService;

    @Autowired
    private WorkerCommandClient workerCommandClient;

    @Override
    public String getPhysicalServiceRoleRuntimeLog(ServiceRoleLogQueryDTO dto) throws Exception {
        ClusterInfoEntity clusterInfo = clusterInfoService.getById(dto.getClusterId());
        FrameServiceRoleEntity serviceRole;
        if ("DS".equalsIgnoreCase(dto.getServiceName())) {
            ClusterServiceInstanceEntity instance = serviceInstanceService
                    .getServiceInstanceByClusterIdAndServiceName(dto.getClusterId(), dto.getServiceName());
            if (instance == null || instance.getFrameServiceId() == null) {
                throw new BusinessException("DS 实例缺少绑定版本定义，拒绝使用最新定义读取日志");
            }
            serviceRole = frameServiceRoleService.getServiceRoleByServiceIdAndServiceRoleName(
                    instance.getFrameServiceId(), dto.getServiceRoleName());
            if (serviceRole == null) {
                throw new BusinessException("DS 绑定版本缺少角色定义，无法读取日志");
            }
        } else {
            serviceRole = frameServiceRoleService.getServiceRoleByFrameCodeAndServiceRoleName(
                    clusterInfo.getClusterFrame(), dto.getServiceRoleName());
        }

        if (serviceRole.getServiceRoleType() == RoleType.CLIENT) {
            return "client service role type does not have any log";
        }

        Map<String, String> globalVariables = GlobalVariables.getVariables(dto.getClusterId());
        String logFile = serviceRole.getLogFile();
        if (StringUtils.isNotBlank(logFile)) {
            logFile = PlaceholderUtils.replacePlaceholders(logFile, globalVariables, Constants.REGEX_VARIABLE);
        }

        ServiceRoleInfo serviceRoleInfo = JSONObject.parseObject(
                serviceRole.getServiceRoleJson(), ServiceRoleInfo.class);
        String user = serviceRoleInfo.getRunAs() != null ? serviceRoleInfo.getRunAs().getUser() : null;
        if (StrUtil.isBlank(user)) {
            user = "root";
        }
        Map<String, String> params = Collections.singletonMap("user", user);
        if (StringUtils.isNotBlank(logFile)) {
            logFile = PlaceholderUtils.replacePlaceholders(logFile, params, Constants.REGEX_VARIABLE);
            log.info("logFile is {}", logFile);
        }
        GetLogCommand command = new GetLogCommand();
        command.setLogFile(logFile);
        command.setBaseDir(PkgInstallPathUtils.getInstallUniHome(serviceRoleInfo));

        log.info("start to get {} log from {}", serviceRole.getServiceRoleName(), dto.getHost());
        ExecResult logResult = workerCommandClient.getLog(dto.getHost(), command.getLogFile(), command.getBaseDir());
        if (logResult == null) {
            throw new BusinessException("获取日志结果为空");
        }
        if (logResult.getExecResult()) {
            return logResult.getExecOut();
        }
        throw new BusinessException(String.format("从%s获取%s日志失败, %s", dto.getHost(), dto.getServiceName(), logResult.getErrorTraceMessage()));
    }
}
