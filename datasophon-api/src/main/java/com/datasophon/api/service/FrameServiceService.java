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

import com.datasophon.common.utils.Result;
import com.datasophon.dao.entity.FrameServiceEntity;

import java.io.Serializable;
import java.util.List;

import com.baomidou.mybatisplus.extension.service.IService;

/**
 * 集群框架版本服务表
 *
 * @author dygao2
 */
public interface FrameServiceService extends IService<FrameServiceEntity> {

    List<FrameServiceEntity> getFrameServiceList(Integer clusterId);

    List<FrameServiceEntity> getBasicFrameServiceList(Integer clusterId);

    List<FrameServiceEntity> listNewest(Integer clusterId, Boolean newest);

    List<FrameServiceEntity> listNewest(Integer clusterId, Boolean newest, java.util.Map<String, String> preferredVersions);

    Result getServiceListByServiceIds(List<Integer> serviceIds);

    FrameServiceEntity getServiceByFrameIdAndServiceNameAndVersion(Integer frameId, String serviceName, String version);

    FrameServiceEntity getServiceByFrameCodeAndServiceName(String clusterFrame, String serviceName);

    List<FrameServiceEntity> getAllFrameServiceByFrameCode(String clusterFrame);

    List<FrameServiceEntity> listServices(List<Integer> serviceIds);

    List<FrameServiceEntity> listSimpleService(List<String> clusterFrames);

    FrameServiceEntity getNewestDefByName(String frameCode, String serviceName);

    /** Reads and locks a physical definition for the duration of the caller's transaction. */
    FrameServiceEntity lockDefinition(Serializable id);

    /** Requires the caller to hold the definition row lock. */
    boolean isReferencedByActiveUpgrade(Integer frameServiceId);
}
