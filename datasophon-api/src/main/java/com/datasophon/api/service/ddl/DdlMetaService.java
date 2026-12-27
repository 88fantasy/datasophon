package com.datasophon.api.service.ddl;

import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.FrameInfoEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.frame.FrameK8sServiceEntity;

import java.util.List;

/**
 * @author zhanghuangbin
 */
public interface DdlMetaService {

    FrameInfoEntity initFramework(String frameCode);

    FrameServiceEntity loadServicePhysicalDdl(List<ClusterInfoEntity> clusters, FrameInfoEntity frameInfo, String serviceName, String serviceDdl);

    FrameServiceEntity loadServicePhysicalDdl(List<ClusterInfoEntity> clusters, FrameInfoEntity frameInfo, String serviceName, String serviceDdl, String metaPath);

    /** The caller supplies a checked snapshot. Batch refresh has no ambient transaction. */
    FrameServiceEntity loadServicePhysicalDdl(List<ClusterInfoEntity> clusters, FrameInfoEntity frameInfo,
                                              PhysicalDdlValidation.Candidate candidate);

    /** Revalidate a scanned storage entry before persisting it in its own transaction. */
    FrameServiceEntity reloadServicePhysicalDdl(List<ClusterInfoEntity> clusters, FrameInfoEntity frameInfo,
                                                ServiceMetaItem item, String snapshot, MetaStorage storage);

    FrameK8sServiceEntity loadServiceK8sDdl(FrameInfoEntity frameInfo, String serviceName, String serviceDdl);

    void updateServicePhysicalDdl(Integer serviceId, String serviceDdl);

    /**
     * 用仍存在的定义回填最新版本静态缓存。调用方已处于提交之后。
     */
    void republishPhysicalCaches(List<ClusterInfoEntity> clusters, FrameInfoEntity frameInfo, FrameServiceEntity service);

    /**
     * 删除该服务名下的框架级缓存。已安装实例的安装目录变量保留。
     */
    void clearPhysicalCaches(String frameCode, String serviceName, List<ClusterInfoEntity> clusters);

    String getServicePhysicalDdl(Integer serviceId);
}
