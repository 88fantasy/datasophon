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

package com.datasophon.api.master.inspection;

import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.common.Constants;
import com.datasophon.dao.entity.ClusterAlertHistory;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.AlertLevel;
import com.datasophon.dao.enums.ServiceRoleState;

import java.util.Date;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;

/** Synchronizes only the survival alert. Role and service state belong to the preceding transaction. */
final class SurvivalAlerts {

    private final ClusterAlertHistoryService alertHistoryService;

    SurvivalAlerts(ClusterAlertHistoryService alertHistoryService) {
        this.alertHistoryService = alertHistoryService;
    }

    void sync(ClusterServiceRoleInstanceEntity role) {
        String target = role.getServiceRoleName() + " Survive";
        ClusterAlertHistory alert = alertHistoryService.getOne(new QueryWrapper<ClusterAlertHistory>()
                .eq(Constants.ALERT_TARGET_NAME, target)
                .eq(Constants.CLUSTER_ID, role.getClusterId())
                .eq(Constants.HOSTNAME, role.getHostname())
                .eq(Constants.IS_ENABLED, 1));
        boolean saved;
        if (role.getServiceRoleState() == ServiceRoleState.RUNNING) {
            if (alert == null) {
                return;
            }
            alert.setIsEnabled(2);
            saved = alertHistoryService.updateById(alert);
        } else if (alert == null) {
            saved = alertHistoryService.save(ClusterAlertHistory.builder()
                    .clusterId(role.getClusterId())
                    .alertGroupName(role.getServiceName().toLowerCase())
                    .alertTargetName(target)
                    .createTime(new Date())
                    .updateTime(new Date())
                    .alertLevel(AlertLevel.EXCEPTION)
                    .alertInfo("")
                    .alertAdvice("restart")
                    .hostname(role.getHostname())
                    .serviceRoleInstanceId(role.getId())
                    .serviceInstanceId(role.getServiceId())
                    .isEnabled(1)
                    .build());
        } else {
            alert.setAlertLevel(AlertLevel.EXCEPTION);
            alert.setUpdateTime(new Date());
            saved = alertHistoryService.updateById(alert);
        }
        if (!saved) {
            throw new IllegalStateException("No survival alert row written");
        }
    }
}
