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

import com.datasophon.api.master.service.AlertService;
import com.datasophon.api.observability.OtelCollectorConfigService;
import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.common.Constants;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Result;
import com.datasophon.dao.entity.ClusterAlertHistory;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.AlertLevel;
import com.datasophon.dao.mapper.ClusterAlertHistoryMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.domain.alert.model.AlertMessage;

import org.apache.commons.lang3.StringUtils;

import java.util.Date;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;

@Service("clusterAlertHistoryService")
@Transactional
public class ClusterAlertHistoryServiceImpl extends ServiceImpl<ClusterAlertHistoryMapper, ClusterAlertHistory>
        implements
            ClusterAlertHistoryService {

    private static final Logger logger = LoggerFactory.getLogger(ClusterAlertHistoryServiceImpl.class);

    @Autowired
    private ClusterServiceRoleInstanceMapper roleInstanceMapper;

    @Autowired
    private AlertService alertService;

    @Autowired
    private OtelCollectorConfigService otelCollectorConfigService;

    @Override
    public void saveAlertHistory(String alertMessage) {
        logger.warn("Receive Alert Message : {}", alertMessage);
        AlertMessage message = JacksonUtils.read(alertMessage, AlertMessage.class);
        alertService.handleAlertMessage(message);
    }

    @Override
    public Result getAlertList(Integer serviceInstanceId) {
        List<ClusterAlertHistory> list = this.list(new QueryWrapper<ClusterAlertHistory>()
                .eq(serviceInstanceId != null, Constants.SERVICE_INSTANCE_ID, serviceInstanceId)
                .eq(Constants.IS_ENABLED, 1)
                .orderByDesc(Constants.CREATE_TIME));
        return Result.success(list);
    }

    @Override
    public Result getAllAlertList(Integer clusterId, Integer page, Integer pageSize) {
        int offset = (page - 1) * pageSize;
        List<ClusterAlertHistory> list = this.list(new QueryWrapper<ClusterAlertHistory>()
                .eq(Constants.CLUSTER_ID, clusterId)
                .eq(Constants.IS_ENABLED, 1)
                .orderByDesc(Constants.CREATE_TIME)
                .last("limit " + offset + "," + pageSize));
        long count = this.count(new QueryWrapper<ClusterAlertHistory>()
                .eq(Constants.CLUSTER_ID, clusterId)
                .eq(Constants.IS_ENABLED, 1));
        return Result.success(list).put(Constants.TOTAL, count);
    }

    @Override
    public IPage<ClusterAlertHistory> getHistoryPage(Integer clusterId, String alertTargetName, String hostname,
                                                     AlertLevel alertLevel, Integer status, Date startTime,
                                                     Date endTime, Integer page, Integer pageSize) {
        int offset = (page - 1) * pageSize;
        LambdaQueryWrapper<ClusterAlertHistory> query = new LambdaQueryWrapper<ClusterAlertHistory>()
                .eq(ClusterAlertHistory::getClusterId, clusterId)
                .like(StringUtils.isNotBlank(alertTargetName),
                        ClusterAlertHistory::getAlertTargetName, alertTargetName)
                .like(StringUtils.isNotBlank(hostname), ClusterAlertHistory::getHostname, hostname)
                .eq(alertLevel != null, ClusterAlertHistory::getAlertLevel, alertLevel)
                .eq(status != null, ClusterAlertHistory::getIsEnabled, status)
                .ge(startTime != null, ClusterAlertHistory::getCreateTime, startTime)
                .le(endTime != null, ClusterAlertHistory::getCreateTime, endTime)
                .orderByDesc(ClusterAlertHistory::getCreateTime)
                .orderByDesc(ClusterAlertHistory::getId);
        long total = this.count(query);
        List<ClusterAlertHistory> records = this.list(query.last("limit " + offset + "," + pageSize));
        Page<ClusterAlertHistory> result = new Page<>(page, pageSize, total);
        result.setRecords(records);
        return result;
    }

    @Override
    public void removeAlertByRoleInstanceIds(List<Integer> ids) {
        ClusterServiceRoleInstanceEntity roleInstanceEntity = roleInstanceMapper.selectById(ids.get(0));
        this.remove(new QueryWrapper<ClusterAlertHistory>()
                .eq(Constants.IS_ENABLED, 1)
                .in(Constants.SERVICE_ROLE_INSTANCE_ID, ids));
        otelCollectorConfigService.pushNodeConfig(roleInstanceEntity.getClusterId(),
                roleInstanceEntity.getHostname(), java.util.Map.of());
    }
}
