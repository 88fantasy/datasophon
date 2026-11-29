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

package com.datasophon.api.utils;

import com.datasophon.api.enums.Status;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.api.load.Application;
import com.datasophon.api.load.ServiceInfoMap;
import com.datasophon.api.load.ServiceRoleMap;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.dsupgrade.DsUpgradeAttemptStore;
import com.datasophon.common.Constants;
import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.PkgInstallPathUtils;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.enums.AlertLevel;

import org.apache.commons.lang3.StringUtils;

import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

import org.slf4j.LoggerFactory;

import com.alibaba.fastjson2.JSON;

import cn.hutool.core.util.StrUtil;

public class CheckUtils {

    /** 巡检 statusRunner 的 gRPC deadline（秒）：周期性检测无需默认 90s，收紧避免慢 Worker 长时间占用线程。 */
    private static final long STATUS_CHECK_DEADLINE_SECONDS = 30;

    private CheckUtils() {
        throw new IllegalStateException("CheckUtils class");
    }

    /**
     * check username
     *
     * @param userName user name
     * @return true if user name regex valid,otherwise return false
     */
    public static boolean checkUserName(String userName) {
        return regexChecks(userName, Constants.REGEX_USER_NAME);
    }

    /**
     * check email
     *
     * @param email email
     * @return true if email regex valid, otherwise return false
     */
    public static boolean checkEmail(String email) {
        if (StringUtils.isEmpty(email)) {
            return false;
        }

        return email.length() > 5 && email.length() <= 40 && regexChecks(email, Constants.REGEX_MAIL_NAME);
    }

    /**
     * check project description
     *
     * @param desc desc
     * @return true if description regex valid, otherwise return false
     */
    public static Map<String, Object> checkDesc(String desc) {
        Map<String, Object> result = new HashMap<>(16);
        if (StringUtils.isNotEmpty(desc) && desc.length() > Constants.TWO_HUNDRRD) {
            result.put(Constants.STATUS, Status.REQUEST_PARAMS_NOT_VALID_ERROR);
            result.put(Constants.MSG,
                    MessageFormat.format(Status.REQUEST_PARAMS_NOT_VALID_ERROR.getMsg(), "desc length"));
        } else {
            result.put(Constants.STATUS, Status.SUCCESS);
        }
        return result;
    }

    /**
     * check password
     *
     * @param password password
     * @return true if password regex valid, otherwise return false
     */
    public static boolean checkPassword(String password) {
        return StringUtils.isNotEmpty(password) && password.length() >= 2 && password.length() <= 20;
    }

    /**
     * check phone
     * phone can be empty.
     *
     * @param phone phone
     * @return true if phone regex valid, otherwise return false
     */
    public static boolean checkPhone(String phone) {
        return StringUtils.isEmpty(phone) || phone.length() == 11;
    }

    /**
     * check params
     *
     * @param userName user name
     * @param password password
     * @param email    email
     * @param phone    phone
     * @return true if user parameters are valid, other return false
     */
    public static boolean checkUserParams(String userName, String password, String email, String phone) {
        return CheckUtils.checkUserName(userName) &&
                CheckUtils.checkEmail(email) &&
                CheckUtils.checkPassword(password) &&
                CheckUtils.checkPhone(phone);
    }

    /**
     * regex check
     *
     * @param str     input string
     * @param pattern regex pattern
     * @return true if regex pattern is right, otherwise return false
     */
    private static boolean regexChecks(String str, Pattern pattern) {
        if (StringUtils.isEmpty(str)) {
            return false;
        }

        return pattern.matcher(str).matches();
    }

    /**
     * statusRunner检测状态
     */
    public static void handlerServiceRoleStatusRunnerCheck(ClusterServiceRoleInstanceEntity roleInstanceEntity,
                                                           Map<String, ClusterServiceRoleInstanceEntity> map) {
        Integer clusterId = roleInstanceEntity.getClusterId();

        ClusterInfoEntity cluster = ServiceConfigUtils.getClusterInfo(clusterId);
        String frameCode = cluster.getClusterFrame();

        ServiceRoleInfo serviceRoleInfo;
        if ("DS".equalsIgnoreCase(roleInstanceEntity.getServiceName())) {
            DsUpgradeAttemptStore attempts = Application.getBean(DsUpgradeAttemptStore.class);
            DsUpgradeAttemptEntity active = attempts.findActive(roleInstanceEntity.getServiceId());
            if (active != null) {
                LoggerFactory.getLogger(CheckUtils.class).info(
                        "DS 实例 {} 存在活动升级尝试 {}，阶段 {}，周期巡检交由升级生命周期负责",
                        roleInstanceEntity.getServiceId(), active.getUpgradeId(), active.getPhase());
                return;
            }
            ClusterServiceInstanceEntity instance = Application.getBean(ClusterServiceInstanceService.class)
                    .getById(roleInstanceEntity.getServiceId());
            if (instance == null || instance.getFrameServiceId() == null) {
                throw new BusinessException("DS 实例缺少绑定版本定义，拒绝使用最新定义巡检");
            }
            FrameServiceRoleEntity definition = Application.getBean(FrameServiceRoleService.class)
                    .getServiceRoleByServiceIdAndServiceRoleName(instance.getFrameServiceId(), roleInstanceEntity.getServiceRoleName());
            if (definition == null || StringUtils.isBlank(definition.getServiceRoleJson())) {
                throw new BusinessException("DS 绑定版本缺少角色定义，拒绝使用最新定义巡检");
            }
            serviceRoleInfo = JSON.parseObject(definition.getServiceRoleJson(), ServiceRoleInfo.class);
            serviceRoleInfo.setParentName(roleInstanceEntity.getServiceName());
        } else {
            String key = frameCode + Constants.UNDERLINE + roleInstanceEntity.getServiceName() + Constants.UNDERLINE
                    + roleInstanceEntity.getServiceRoleName();
            serviceRoleInfo = ServiceRoleMap.get(key);
            ServiceInfo serviceInfo =
                    ServiceInfoMap.get(frameCode + Constants.UNDERLINE + roleInstanceEntity.getServiceName());
        }

        if (serviceRoleInfo.getStatusRunner() == null
                || StrUtil.isBlank(serviceRoleInfo.getStatusRunner().getProgram())) {
            // 不写则不执行检测命令
            return;
        }

        String linkDirName = PkgInstallPathUtils.getLinkDirName(serviceRoleInfo);
        ArrayList<String> commandList = new ArrayList<>();
        commandList.add(linkDirName + Constants.SLASH + serviceRoleInfo.getStatusRunner().getProgram());
        commandList.addAll(serviceRoleInfo.getStatusRunner().getArgs());
        try {
            WorkerCommandClient workerCommandClient =
                    Application.getBean(WorkerCommandClient.class);
            ExecResult execResult = workerCommandClient.executeCmd(
                    roleInstanceEntity.getHostname(), commandList, STATUS_CHECK_DEADLINE_SECONDS);
            if (execResult.getExecResult()) {
                ServiceAlertUtils.recoverAlert(roleInstanceEntity);
            } else {
                String alertTargetName = roleInstanceEntity.getServiceRoleName() + " Survive";
                ServiceAlertUtils.saveAlert(roleInstanceEntity, alertTargetName, AlertLevel.EXCEPTION, "restart");
            }
        } catch (Exception e) {
            // save alert
            String alertTargetName = roleInstanceEntity.getServiceRoleName() + " Survive";
            ServiceAlertUtils.saveAlert(roleInstanceEntity, alertTargetName, AlertLevel.EXCEPTION, "restart");
        }
    }
}
