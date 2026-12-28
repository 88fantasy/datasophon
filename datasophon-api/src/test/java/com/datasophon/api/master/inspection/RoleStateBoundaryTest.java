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

import static com.datasophon.api.master.inspection.RoleStateScan.API;
import static com.datasophon.api.master.inspection.RoleStateScan.CHAIN;
import static com.datasophon.api.master.inspection.RoleStateScan.CLIENT;
import static com.datasophon.api.master.inspection.RoleStateScan.DB;
import static com.datasophon.api.master.inspection.RoleStateScan.INSPECTION;
import static com.datasophon.api.master.inspection.RoleStateScan.MAPPER;
import static com.datasophon.api.master.inspection.RoleStateScan.SERVICE;
import static com.datasophon.api.master.inspection.RoleStateScan.TABLE;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RoleStateBoundaryTest {

    private static final String CONTROLLER = API + "controller.ClusterServiceRoleInstanceController#";
    private static final String IMPLEMENTATION = API + "service.impl.ClusterServiceRoleInstanceServiceImpl#";
    private static final String COMMAND = API + "utils.ServiceCommandUtils#";
    private static final String DORIS = API + "utils.ServiceAlertUtils#";
    private static final String UPGRADE = API + "master.strategy.UpgradeStrategySupport#";
    private static final String RECOVERY = API + "service.upgrade.impl.ServiceUpgradeRecoveryServiceImpl#";
    private static final String XML = "resources/mapper/ClusterServiceRoleInstanceMapper.xml#";
    private static final String UPDATE = "UPDATE " + TABLE;

    // Each target permits one call, even inside an already registered method. No package exemptions.
    private record Permit(String owner, String reason, String source, String... targets) {
    }

    private static final List<Permit> PERMITS = List.of(
            new Permit("通用巡检", "按角色预约探测顺序", INSPECTION + "RoleInspection#prepareProbe", MAPPER + "#reserveProbe"),
            new Permit("通用巡检", "仅接受最新探测结果", INSPECTION + "RoleInspection#persistObservation", MAPPER + "#recordObservation"),
            new Permit("通用巡检", "行内原子递增探测序号", MAPPER + "#reserveProbe", UPDATE),
            new Permit("通用巡检", "比较序号后写观测和可靠状态", XML + "recordObservation", UPDATE),

            new Permit("升级", "旧角色已确认停止", UPGRADE + "stopOldRoles", COMMAND + "updateServiceRoleState"),
            new Permit("升级", "安装并确认目标角色", UPGRADE + "persistTargetRoleMetadata", COMMAND + "saveServiceInstallInfo", COMMAND + "updateServiceRoleState"),
            new Permit("回滚", "原版本健康后恢复登记状态", RECOVERY + "closeHealthyRollback", COMMAND + "updateServiceRoleState"),
            new Permit("回滚", "读回已运行或成功启动旧角色", RECOVERY + "startOldRoles", COMMAND + "updateServiceRoleState", COMMAND + "updateServiceRoleState"),
            new Permit("回滚", "标记已停角色", RECOVERY + "markRoleInstancesStopped", COMMAND + "updateServiceRoleState"),
            new Permit("回滚", "清除本次新增的目标角色", RECOVERY + "removeCreatedTargetRoleMetadata", SERVICE + "#removeById"),

            new Permit("普通命令", "安装动作完成后登记", API + "master.strategy.ServiceRoleExecutor#getCommandPostAction", COMMAND + "saveServiceInstallInfo"),
            new Permit("普通命令", "启停完成后同步状态", API + "master.strategy.ServiceRoleExecutor#updateServiceRoleState", COMMAND + "updateServiceRoleState"),
            new Permit("命令与升级", "新增已安装的角色", COMMAND + "saveServiceInstallInfo", SERVICE + "#save"),
            new Permit("命令与升级", "写回角色启停结果", COMMAND + "updateServiceRoleState", SERVICE + "#updateById"),

            new Permit("外部告警", "触发时登记停止或告警", API + "master.service.AlertService#handleFiringAlert", SERVICE + "#updateById"),
            new Permit("外部告警", "恢复时保留其他告警", API + "master.service.AlertService#handleResolvedAlert", SERVICE + "#updateById"),
            new Permit("Doris FE", "同步前端成员存活告警", API + "strategy.FEHandlerStrategy#resolveProcInfoAlert", DORIS + "saveAlert", DORIS + "recoverAlert"),
            new Permit("Doris BE", "同步后端成员存活告警", API + "strategy.BEHandlerStrategy#resolveProcInfoAlert", DORIS + "saveAlert", DORIS + "recoverAlert"),
            new Permit("Doris Observer", "同步观察节点存活告警", API + "strategy.FEObserverHandlerStartegy#resolveProcInfoAlert", DORIS + "saveAlert", DORIS + "recoverAlert"),
            new Permit("Doris 巡检", "成员异常时写入角色告警状态", DORIS + "saveAlert", SERVICE + "#updateById"),
            new Permit("Doris 巡检", "成员恢复时登记运行", DORIS + "recoverAlert", SERVICE + "#updateById"),

            new Permit("旧角色接口", "兼容创建请求", CONTROLLER + "save", SERVICE + "#save"),
            new Permit("旧角色接口", "兼容实体编辑请求", CONTROLLER + "update", SERVICE + "#updateById"),
            new Permit("退役", "入口委托退役服务", CONTROLLER + "decommissionNode", SERVICE + "#decommissionNode"),
            new Permit("退役", "标记数据节点退役中", IMPLEMENTATION + "decommissionNode", SERVICE + "#updateById"),
            new Permit("旧角色接口", "删除前检查升级与运行状态", CONTROLLER + "delete", SERVICE + "#deleteServiceRole"),
            new Permit("角色接口 V2", "复用受保护删除", API + "controller.v2.ClusterServiceRoleInstanceV2Controller#delete", SERVICE + "#deleteServiceRole"),
            new Permit("服务删除", "级联清理角色", API + "service.impl.ClusterServiceInstanceServiceImpl#delServiceInstance", SERVICE + "#deleteServiceRole"),
            new Permit("角色删除", "删除已锁定的非运行角色", IMPLEMENTATION + "deleteServiceRole", SERVICE + "#removeByIds"),
            new Permit("旧 Mapper", "仅保留未调用的停止角色清理实现", MAPPER + "#reomveRoleInstance", MAPPER + "#delete"),

            new Permit("角色组", "绑定角色组并同步重启标志", API + "service.impl.ClusterServiceInstanceRoleGroupServiceImpl#bind", MAPPER + "#updateById"),
            new Permit("APISIX", "下发配置后清除重启标志", API + "service.ApisixGatewayConfigService#resetNeedRestart", SERVICE + "#updateBatchById"),
            new Permit("DDL", "配置变更标记重启", API + "service.ddl.impl.DdlMetaServiceImpl#updateServiceInstanceConfig", CHAIN + "#update"),
            new Permit("服务配置", "保存配置后通知角色组", API + "service.impl.ServiceInstallServiceImpl#applyServiceConfig", SERVICE + "#updateToNeedRestart"),
            new Permit("Worker 注册", "主机服务变更后标记重启", API + "master.service.WorkerStartService#autoAddServiceOperatorNeeded", SERVICE + "#updateToNeedRestartByHost"),
            new Permit("角色配置", "按组委托标记重启", IMPLEMENTATION + "updateToNeedRestart", MAPPER + "#updateToNeedRestart"),
            new Permit("角色配置", "按主机委托标记重启", IMPLEMENTATION + "updateToNeedRestartByHost", MAPPER + "#updateToNeedRestartByHost"),
            new Permit("角色配置", "按组更新重启标志", XML + "updateToNeedRestart", UPDATE),
            new Permit("角色配置", "按主机更新重启标志", XML + "updateToNeedRestartByHost", UPDATE),
            new Permit("历史迁移", "2.2.3 更名 AlertServer", "resources/db/migration/2.2.3/V2.2.3__DML.sql", UPDATE));

    private static List<String> permits() {
        return PERMITS.stream().flatMap(permit -> Arrays.stream(permit.targets())
                .map(target -> permit.source() + " -> " + target)).toList();
    }

    private static List<String> violations(RoleStateScan scan) {
        var remaining = new ArrayList<>(permits());
        var errors = new ArrayList<String>();
        scan.clientViolations.forEach(edge -> errors.add("WORKER " + edge));
        for (String edge : scan.writes) {
            if (!remaining.remove(edge)) {
                errors.add("WRITE " + edge);
            }
        }
        scan.cycles.forEach(path -> errors.add("CYCLE " + path));
        return errors;
    }

    @Test
    void productionHasOnlyTheRegisteredWritersAndNoInspectionCycleOrClientBypass() throws Exception {
        var scan = RoleStateScan.read(Path.of("src/main"));
        assertThat(violations(scan)).isEmpty();
        // 19 persistence calls, 21 delegations, 5 SQL definitions. Retire stale entries too.
        assertThat(PERMITS).allMatch(permit -> !permit.owner().isBlank() && !permit.reason().isBlank());
        assertThat(permits()).hasSize(45);
        assertThat(scan.writes).containsExactlyInAnyOrderElementsOf(permits());
    }

    @TempDir
    Path fixtures;

    private void source(String file, String text) throws Exception {
        Files.writeString(fixtures.resolve(file), text);
    }

    private void rejects(String... expected) throws Exception {
        var errors = violations(RoleStateScan.read(fixtures));
        assertThat(errors).containsExactlyInAnyOrder(expected);
        // Keep the evidence in Surefire XML even when the application test profile suppresses INFO.
        errors.forEach(error -> System.out.println("Expected violation: " + error));
    }

    @Test
    void rejectsDirectWorkerCall() throws Exception {
        source("Bypass.java", """
                package com.datasophon.api.other;
                class Bypass {
                    void run(com.datasophon.api.grpc.WorkerCommandClient client) { client.ping("node"); }
                }
                """);
        rejects("WORKER " + API + "other.Bypass -> " + CLIENT);
    }

    @Test
    void rejectsRoleWritesThroughAliasesGenericRepositoriesMethodReferencesAndChains() throws Exception {
        source("Bypass.java", """
                package com.datasophon.api.other;
                import com.datasophon.api.service.ClusterServiceRoleInstanceService;
                import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
                import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
                import com.datasophon.dao.enums.ServiceRoleState;
                import com.baomidou.mybatisplus.extension.service.IService;
                class Bypass {
                    void write(ClusterServiceRoleInstanceService service, ClusterServiceRoleInstanceMapper mapper,
                               ClusterServiceRoleInstanceEntity row) {
                        var alias = service;
                        alias.updateById(row);
                        IService<ClusterServiceRoleInstanceEntity> repository = alias;
                        repository.saveOrUpdate(row);
                        mapper.updateById(row);
                        java.util.function.Consumer<ClusterServiceRoleInstanceEntity> save = mapper::insert;
                        alias.lambdaUpdate().set(ClusterServiceRoleInstanceEntity::getServiceRoleState, ServiceRoleState.STOP).update();
                        mapper.recordObservation(row);
                        com.baomidou.mybatisplus.extension.toolkit.Db.updateById(row);
                    }
                }
                """);
        String source = "WRITE " + API + "other.Bypass#write -> ";
        rejects(source + SERVICE + "#updateById", source + SERVICE + "#saveOrUpdate", source + MAPPER + "#updateById",
                source + MAPPER + "#insert", source + CHAIN + "#update", source + MAPPER + "#recordObservation", source + DB + "#updateById");
    }

    @Test
    void rejectsSqlInAnnotationsMappersAndScripts() throws Exception {
        source("Other.java", """
                package com.datasophon.api.other;
                interface Other {
                    String TABLE = "t_ddh_cluster_service_role_instance";
                    @org.apache.ibatis.annotations.Update("UPDATE " + TABLE + " SET service_role_state=2")
                    int overwrite();
                }
                """);
        source("Other.xml", """
                <mapper namespace="other">
                    <sql id="roles">`ddh`.`t_ddh_cluster_service_role_instance`</sql>
                    <update id="overwrite">update /* reason */ <include refid="roles"/><set>service_role_state=2</set></update>
                </mapper>
                """);
        source("Other.sql", "DELETE FROM t_ddh_cluster_service_role_instance WHERE id = 1");
        rejects("WRITE " + API + "other.Other#overwrite -> " + UPDATE,
                "WRITE Other.xml#overwrite -> " + UPDATE, "WRITE Other.sql -> DELETE FROM " + TABLE);
    }

    @Test
    void rejectsAnExtraCallEvenInsideARegisteredMethod() throws Exception {
        source("AlertService.java", """
                package com.datasophon.api.master.service;
                class AlertService {
                    void handleFiringAlert(com.datasophon.api.service.ClusterServiceRoleInstanceService roles,
                                           com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity role) {
                        roles.updateById(role);
                        roles.updateById(role);
                    }
                }
                """);
        rejects("WRITE " + API + "master.service.AlertService#handleFiringAlert -> " + SERVICE + "#updateById");
    }

    @Test
    void rejectsDirectInspectionCycle() throws Exception {
        source("Check.java", """
                package com.datasophon.api.master.inspection;
                class Check { Writer writer; }
                class Writer { Check check; }
                """);
        rejects("CYCLE " + INSPECTION + "Check -> " + INSPECTION + "Writer -> " + INSPECTION + "Check",
                "CYCLE " + INSPECTION + "Writer -> " + INSPECTION + "Check -> " + INSPECTION + "Writer");
    }

    @Test
    void rejectsTransitiveInspectionCycleThroughAnInjectedContract() throws Exception {
        source("Check.java", """
                package com.datasophon.api.master.inspection;
                public class Check { com.datasophon.api.other.Contract contract; }
                """);
        source("Contract.java", """
                package com.datasophon.api.other;
                public interface Contract {}
                class Impl implements Contract { Bridge bridge; }
                class Bridge { com.datasophon.api.master.inspection.Check check; }
                """);
        rejects("CYCLE " + INSPECTION + "Check -> " + API + "other.Impl -> " + API + "other.Bridge -> " + INSPECTION + "Check");
    }

    @Test
    void rejectsAPackageReturnEvenToADifferentInspectionComponent() throws Exception {
        source("Check.java", """
                package com.datasophon.api.master.inspection;
                class Check { com.datasophon.api.other.Outside outside; }
                """);
        source("Result.java", "package com.datasophon.api.master.inspection; public class Result {}");
        source("Outside.java", """
                package com.datasophon.api.other;
                public class Outside { com.datasophon.api.master.inspection.Result result; }
                """);
        rejects("CYCLE " + INSPECTION + "Check -> " + API + "other.Outside -> " + INSPECTION + "Result");
    }

    @Test
    void permitsPresentationReadsAdapterAndUpgradeOwnership() throws Exception {
        source("View.java", """
                package com.datasophon.api.other;
                import com.datasophon.dao.enums.ServiceRoleState;
                class View {
                    void render(com.datasophon.api.dto.v2.ServiceRoleInstanceResponse dto,
                                com.datasophon.api.service.ClusterServiceRoleInstanceService roles) {
                        var row = roles.getById(1);
                        row.setServiceRoleState(ServiceRoleState.RUNNING);
                        dto.setServiceRoleState(row.getServiceRoleState().name());
                        roles.lambdaUpdate().setSql("service_role_state = 1");
                        roles.update().set("service_role_state", 1);
                    }
                }
                """);
        source("GrpcWorkerCallAdapter.java", """
                package com.datasophon.api.master.transport;
                class GrpcWorkerCallAdapter {
                    void ping(com.datasophon.api.grpc.WorkerCommandClient client) { client.ping("node"); }
                }
                """);
        source("ServiceUpgradeRecoveryServiceImpl.java", """
                package com.datasophon.api.service.upgrade.impl;
                import static com.datasophon.api.utils.ServiceCommandUtils.updateServiceRoleState;
                class ServiceUpgradeRecoveryServiceImpl {
                    void markRoleInstancesStopped() {
                        updateServiceRoleState(com.datasophon.common.enums.CommandType.STOP_SERVICE,
                                "Role", "host", 1, com.datasophon.dao.enums.ServiceRoleState.STOP);
                    }
                }
                """);
        source("Query.sql", """
                -- UPDATE t_ddh_cluster_service_role_instance SET service_role_state = 2
                SELECT service_role_state FROM t_ddh_cluster_service_role_instance;
                UPDATE t_ddh_cluster_service_role_instance_webuis SET name='link';
                """);
        var scan = RoleStateScan.read(fixtures);
        assertThat(violations(scan)).isEmpty();
        assertThat(scan.writes).containsExactly(RECOVERY + "markRoleInstancesStopped -> " + COMMAND + "updateServiceRoleState");
    }
}
