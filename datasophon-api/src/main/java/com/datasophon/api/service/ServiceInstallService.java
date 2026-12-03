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

package com.datasophon.api.service;

import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceRoleHostMapping;
import com.datasophon.common.utils.Result;

import java.io.IOException;
import java.util.List;

import jakarta.servlet.http.HttpServletResponse;

public interface ServiceInstallService {

    List<ServiceConfig> getServiceConfigOption(Integer clusterId, String serviceName);

    List<ServiceConfig> getServiceConfigFromDdl(Integer clusterId, String serviceName);

    List<ServiceConfig> getServiceConfigFromDdl(Integer clusterId, String serviceName, Integer frameServiceId);

    void saveServiceConfig(Integer clusterId, String serviceName, List<ServiceConfig> configJson,
                           Integer roleGroupId);

    void saveServiceConfig(Integer clusterId, String serviceName, List<ServiceConfig> configJson,
                           Integer roleGroupId, Integer frameServiceId);

    void saveDeploymentServiceConfig(Integer clusterId, String serviceName, Integer frameServiceId);

    /** Saves the default DS role configuration used by the current deployment transaction. */
    void saveDsDeploymentServiceConfig(Integer clusterId, String targetVersion);

    void saveServiceRoleHostMapping(Integer clusterId, List<ServiceRoleHostMapping> list);

    void saveDeploymentRoleHostMapping(Integer clusterId, List<ServiceRoleHostMapping> list,
                                       java.util.Map<String, com.datasophon.dao.entity.FrameServiceEntity> targets);

    /** Saves the DS mapping used by the current deployment transaction. */
    void saveDsDeploymentRoleHostMapping(Integer clusterId, List<ServiceRoleHostMapping> list, String targetVersion);

    Result getServiceRoleDeployOverview(Integer clusterId);

    default void downloadTemplate(String frameCode, String serviceName, String templateName, HttpServletResponse response) throws IOException {
        downloadTemplate(frameCode, serviceName, templateName, null, response);
    }

    void downloadTemplate(String frameCode, String serviceName, String templateName, String metaPath, HttpServletResponse response) throws IOException;

    Result getServiceRoleHostMapping(Integer clusterId);

    Result checkServiceDependency(Integer clusterId, List<Integer> serviceIds);
}
