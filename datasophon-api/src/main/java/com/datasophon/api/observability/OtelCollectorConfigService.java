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

package com.datasophon.api.observability;

import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ServiceInstallService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.utils.PackageUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceRoleRunner;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

import cn.hutool.crypto.SecureUtil;

/** OTELCOLLECTOR 配置下发主干：按节点重生成配置(otelcol.yaml + otelcol.env)→ 推送 → 重启。 */
@Service
public class OtelCollectorConfigService {

    private static final Logger log = LoggerFactory.getLogger(OtelCollectorConfigService.class);

    public static final String SERVICE_NAME = "OTELCOLLECTOR";
    public static final String ROLE_NAME = "OtelCollector";
    static final String LOCAL_SCRAPE_JOBS_YAML = "localScrapeJobsYaml";
    static final String NODE_HOSTNAME = "nodeHostname";

    private final WorkerCallAdapter workerCallAdapter;
    private final ServiceInstallService installService;
    private final OtelScrapeConfigBuilder scrapeConfigBuilder;
    private final ClusterServiceInstanceService serviceInstanceService;
    private final ClusterServiceInstanceRoleGroupService roleGroupService;
    private final ClusterServiceRoleGroupConfigService roleGroupConfigService;
    private final ServiceDefinitionResolver definitionResolver;
    private final ClusterServiceRoleInstanceMapper roles;
    private final ServiceUpgradeAttemptStore attempts;

    public OtelCollectorConfigService(WorkerCallAdapter workerCallAdapter,
                                      ServiceInstallService installService,
                                      OtelScrapeConfigBuilder scrapeConfigBuilder,
                                      ClusterServiceInstanceService serviceInstanceService,
                                      ClusterServiceInstanceRoleGroupService roleGroupService,
                                      ClusterServiceRoleGroupConfigService roleGroupConfigService,
                                      ServiceDefinitionResolver definitionResolver,
                                      ClusterServiceRoleInstanceMapper roles,
                                      ServiceUpgradeAttemptStore attempts) {
        this.workerCallAdapter = workerCallAdapter;
        this.installService = installService;
        this.scrapeConfigBuilder = scrapeConfigBuilder;
        this.serviceInstanceService = serviceInstanceService;
        this.roleGroupService = roleGroupService;
        this.roleGroupConfigService = roleGroupConfigService;
        this.definitionResolver = definitionResolver;
        this.roles = roles;
        this.attempts = attempts;
    }

    /**
     * 为指定节点构建 OTELCOLLECTOR 的 GenerateServiceConfigCommand，含 otelcol.yaml 和 otelcol.env 双 generator。
     */
    public GenerateServiceConfigCommand buildConfigCommand(
                                                           Integer clusterId, String hostname, Map<String, String> params) {
        return buildConfigCommand(clusterId, params,
                serviceInstanceService.getServiceInstanceByClusterIdAndServiceName(clusterId, SERVICE_NAME));
    }

    private GenerateServiceConfigCommand buildConfigCommand(Integer clusterId, Map<String, String> params,
                                                            ClusterServiceInstanceEntity instance) {
        Map<Generators, List<ServiceConfig>> fileMap = new HashMap<>();
        fileMap.put(generator("otelcol.yaml", "otelcol.ftl"), toConfigs(params));
        fileMap.put(generator("otelcol.env", "otelcol-env.ftl"), toConfigs(params));

        GenerateServiceConfigCommand cmd = new GenerateServiceConfigCommand();
        cmd.setClusterId(clusterId);
        cmd.setServiceInstanceId(instance == null ? null : instance.getId());
        cmd.setServiceName(SERVICE_NAME);
        cmd.setFrameCode(OtelSchema.FRAMEWORK);
        cmd.setServiceRoleName(ROLE_NAME);
        cmd.setCofigFileMap(fileMap);
        if (instance != null && instance.getFrameServiceId() != null) {
            FrameServiceEntity definition = definitionResolver.resolveForInstance(instance);
            cmd.setFrameCode(definition.getFrameCode());
            cmd.setMetaPath(definition.getMetaPath());
            cmd.setDecompressPackageName(definition.getDecompressPackageName());
        } else {
            cmd.setDecompressPackageName(decompressPackageName());
        }
        return cmd;
    }

    /**
     * Worker 侧按 decompressPackageName 拼出配置文件真实写入路径(见 PkgInstallPathUtils.getInstallHome)，
     * 缺失时会写到 install.path 下字面量 "null" 目录，不落到 otelcol 实际运行的安装目录。
     * PackageUtils 是 LoadServiceMeta 加载阶段为每个服务(不分 arch)填入的代表性解压目录名缓存，
     * 与其他服务共用同一份已验证的解析结果，不重复实现按架构解析逻辑。
     */
    private static String decompressPackageName() {
        return PackageUtils.getServiceDcPackageName(OtelSchema.FRAMEWORK, SERVICE_NAME);
    }

    /**
     * 下发配置并重启节点上的 otelcol：先 configure，成功后才 restart；configure 失败则短路返回。
     */
    public ExecResult pushNodeConfig(
                                     Integer clusterId, String hostname, Map<String, String> params) {
        if (clusterId == null || hostname == null || hostname.isBlank()) {
            return ExecResult.error("缺少采集器集群或主机");
        }
        var instance = serviceInstanceService.getServiceInstanceByClusterIdAndServiceName(clusterId, SERVICE_NAME);
        if (instance == null || instance.getId() == null) {
            return ExecResult.error("集群未安装采集器");
        }
        try {
            return attempts.withExecutionLock(instance.getId(), () -> pushUnderLock(instance, clusterId, hostname, params));
        } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
            log.warn("Cannot confirm collector execution lock on {}: {}", hostname, e.getMessage());
            return ExecResult.error(e.getMessage());
        }
    }

    // 注册、命令收尾和手动推送共用入口。锁外查询只用于定位实例，必须在锁内重读版本和角色。
    private ExecResult pushUnderLock(ClusterServiceInstanceEntity expected, Integer clusterId,
                                     String hostname, Map<String, String> params) {
        Integer id = expected.getId();
        var current = serviceInstanceService.getServiceInstanceByClusterIdAndServiceName(clusterId, SERVICE_NAME);
        if (current == null || !id.equals(current.getId())
                || !Objects.equals(expected.getFrameServiceId(), current.getFrameServiceId())) {
            return ExecResult.error("采集器实例或版本已变化，请重新确认后推送");
        }
        var role = roles.getOneServiceRole(ROLE_NAME, hostname, clusterId);
        if (role == null || !id.equals(role.getServiceId()) || role.getServiceRoleState() != ServiceRoleState.RUNNING) {
            return ExecResult.error("节点没有正在运行的采集器");
        }
        if (attempts.findActive(id) != null || attempts.hasPendingCommand(id)) {
            log.info("Skipping collector refresh on {} during upgrade or pending command", hostname);
            return ExecResult.error("采集器存在未完成的升级或命令");
        }
        GenerateServiceConfigCommand cfg = buildConfigCommand(clusterId, effectiveParams(clusterId, hostname, params), current);
        attempts.assertExecutionLockHeld(id);
        ExecResult configured = workerCallAdapter.configureServiceRole(hostname, cfg);
        if (configured == null || !configured.getExecResult()) {
            log.warn("otelcol configure failed on {}, skip restart", hostname);
            return configured != null ? configured : ExecResult.error("configure returned null");
        }
        ServiceRoleOperateCommand op = new ServiceRoleOperateCommand();
        op.setServiceName(SERVICE_NAME);
        op.setServiceRoleName(ROLE_NAME);
        op.setCommandType(CommandType.RESTART_SERVICE);
        op.setRestartRunner(restartRunner());
        attempts.assertExecutionLockHeld(id);
        ExecResult restarted = workerCallAdapter.restartServiceRole(hostname, op);
        if (restarted != null && restarted.getExecResult()) {
            attempts.assertExecutionLockHeld(id);
            persistConfig(id, params);
        }
        return restarted;
    }

    /**
     * 这条推送路径直接下发给 Worker、绕开了配置向导的保存动作，不会自动回写数据库；不补上这一步的话，
     * 配置 Tab 和后续正常的重新配置/重启都会读到旧值，把这次切换悄悄覆盖回去。只回写调用方显式传入的
     * params(如 exporterMode/doris* 连接信息)，不落 effectiveParams 里按节点计算出来的
     * localScrapeJobsYaml/nodeHostname，避免把单节点的临时值污染成全组共享的声明式配置。
     */
    private void persistConfig(Integer instanceId, Map<String, String> params) {
        if (params == null || params.isEmpty()) {
            return;
        }
        ClusterServiceInstanceRoleGroup roleGroup =
                roleGroupService.getDefaultRoleGroupByServiceInstanceId(instanceId);
        if (roleGroup == null) {
            return;
        }
        ClusterServiceRoleGroupConfig config = roleGroupConfigService.getConfigByRoleGroupId(roleGroup.getId());
        if (config == null) {
            return;
        }
        List<ServiceConfig> configs = JSONArray.parseArray(config.getConfigJson(), ServiceConfig.class);
        Map<String, ServiceConfig> byName = new HashMap<>();
        for (ServiceConfig existing : configs) {
            byName.put(existing.getName(), existing);
        }
        for (Map.Entry<String, String> e : params.entrySet()) {
            ServiceConfig existing = byName.get(e.getKey());
            if (existing != null) {
                existing.setValue(e.getValue());
            } else {
                ServiceConfig created = new ServiceConfig();
                created.setName(e.getKey());
                created.setValue(e.getValue());
                created.setConfigType("map");
                configs.add(created);
            }
        }
        String configJson = JSONObject.toJSONString(configs);
        config.setConfigJson(configJson);
        config.setConfigJsonMd5(SecureUtil.md5(configJson));
        roleGroupConfigService.updateById(config);
    }

    /**
     * service_ddl.json 里 control.sh 的 stopRunner(600s) + startRunner(60s)
     * 之和，对应 control.sh restart 内部 stop; sleep 2s; start 的完整耗时。
     */
    private static ServiceRoleRunner restartRunner() {
        ServiceRoleRunner runner = new ServiceRoleRunner();
        runner.setProgram("control.sh");
        runner.setArgs(List.of("restart"));
        runner.setTimeout("660");
        return runner;
    }

    private Map<String, String> effectiveParams(Integer clusterId, String hostname, Map<String, String> params) {
        Map<String, String> effective = serviceParams(clusterId);
        if (params != null) {
            effective.putAll(params);
        }
        if (!effective.containsKey(LOCAL_SCRAPE_JOBS_YAML)) {
            effective.put(LOCAL_SCRAPE_JOBS_YAML, scrapeConfigBuilder.build(clusterId, hostname));
        }
        effective.put(NODE_HOSTNAME, hostname);
        return effective;
    }

    /**
     * 已存配置叠加 DDL 兜底：服务安装后才加入 DDL 的参数(如 carbonReceiverPort)在持久化配置里要么整条缺失，
     * 要么条目在而 value 为 null(DDL 刷新写入了条目但没有回填值)，两种形态都会让模板渲染抛
     * "evaluated to null or missing"，整个配置下发失败 —— 现场表现为 otelcol.yaml 停在旧版本、
     * 没有 carbon receiver 段，Spark 任务流速指标静默收不到。
     *
     * <p>所以两层都要兜：{@link ServiceConfigUtils#addAll} 按名字补齐整条缺失的参数(以左侧为准，
     * 用户改过的值不会被 DDL 默认值盖回去)；取值时再用 defaultValue 兜住 value 为 null 的条目 ——
     * 只靠前者补不了"条目在、值为空"这种形态。
     */
    private Map<String, String> serviceParams(Integer clusterId) {
        Map<String, String> params = new HashMap<>();
        try {
            List<ServiceConfig> persisted = installService.getServiceConfigOption(clusterId, SERVICE_NAME);
            List<ServiceConfig> configs = ServiceConfigUtils.addAll(
                    persisted == null ? new ArrayList<>() : new ArrayList<>(persisted),
                    installService.getServiceConfigFromDdl(clusterId, SERVICE_NAME));
            for (ServiceConfig config : configs) {
                if (config.getName() == null) {
                    continue;
                }
                Object value = config.getValue() != null ? config.getValue() : config.getDefaultValue();
                if (value != null) {
                    params.put(config.getName(), String.valueOf(value));
                }
            }
        } catch (RuntimeException e) {
            log.warn("Failed to load {} service config for cluster {}: {}", SERVICE_NAME, clusterId, e.getMessage());
        }
        return params;
    }

    private static Generators generator(String filename, String template) {
        Generators g = new Generators();
        g.setFilename(filename);
        g.setOutputDirectory("config");
        g.setConfigFormat("custom");
        g.setTemplateName(template);
        return g;
    }

    private static List<ServiceConfig> toConfigs(Map<String, String> params) {
        List<ServiceConfig> list = new ArrayList<>();
        for (Map.Entry<String, String> e : params.entrySet()) {
            ServiceConfig sc = new ServiceConfig();
            sc.setName(e.getKey());
            sc.setValue(e.getValue());
            sc.setConfigType("map");
            sc.setRequired(true);
            sc.setEnabled(true);
            list.add(sc);
        }
        return list;
    }
}
