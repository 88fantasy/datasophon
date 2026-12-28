package com.datasophon.worker.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoInteractions;

import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeResult;
import com.datasophon.grpc.api.TypedRole;
import com.datasophon.worker.strategy.DsCommandExecutionJournal;
import com.datasophon.worker.strategy.DsSchemaMigration;
import com.datasophon.worker.strategy.OtelCollectorRoleStopVerifier;
import com.datasophon.worker.strategy.ServiceNodeDeployment;
import com.datasophon.worker.strategy.ServiceRoleStrategyContext;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cn.hutool.core.util.ServiceLoaderUtil;
import io.grpc.stub.StreamObserver;

class RoleRequestTest {

    private static ServiceRoleRequest conflict() throws IOException {
        try (var input = RoleRequestTest.class.getResourceAsStream("/role-conflict.pb")) {
            return ServiceRoleRequest.parseFrom(input);
        }
    }

    @Test
    void typedOnlyRestoresDefaultsAndExplicitValuesWithOrWithoutAnExtension() throws Exception {
        var typed = TypedRole.newBuilder().setServiceName("TEST").setServiceRoleName("Worker").setClusterId(0)
                .setFrameCode("").setDeliveryId(0).setCreateDecompressDir(false).setSlave(false).setTimes(0).setCommandType("START");
        var request = ServiceRoleRequest.newBuilder().setTypedRole(typed).build();
        var command = RoleRequest.decode(request, ServiceRoleOperateCommand.class).command();
        assertThat(command.isCheckStatus()).isTrue();
        assertThat(command.getClusterId()).isZero();
        assertThat(command.getFrameCode()).isEmpty();
        assertThat(command.getCreateDecompressDir()).isFalse();
        assertThat(command.getDeliveryId()).isZero();
        assertThat(command.getTimes()).isZero();
        assertThat(command.getCommandType()).isEqualTo(CommandType.START_SERVICE);
        var withExtensions = request.toBuilder().setTypedRole(typed.setCheckStatus(false).setClusterId(5)).setJsonPayload("""
                {"dsCommandIdentity":{"clusterId":5,"serviceInstanceId":17,"upgradeId":"u","commandId":"recovery"},
                 "variables":{"mode":"sample"},"startRunner":{"program":"run","args":["start"]},"futureKey":[0,false]}
                """).build();
        var decoded = RoleRequest.decode(withExtensions, ServiceRoleOperateCommand.class);
        assertThat(decoded.command().isCheckStatus()).isFalse();
        assertThat(decoded.command().getVariables()).containsEntry("mode", "sample");
        assertThat(decoded.command().getStartRunner().getArgs()).containsExactly("start");
        assertThat(decoded.command().getDsCommandIdentity()).isEqualTo(new DsCommandIdentity(5, 17, "u", "recovery"));
        assertThat(decoded.wire().getJsonPayload()).contains("futureKey");
    }

    @Test
    void equivalentNumbersAndRoleTypesPreserveTheOriginalSnapshot() throws Exception {
        var wire = ServiceRoleRequest.newBuilder().setJsonPayload("""
                {"deliveryId":0,"serviceRoleType":"WORKER","slave":false,"checkStatus":true}
                """).setTypedRole(TypedRole.newBuilder().setDeliveryId(0).setServiceRoleType("worker").setCheckStatus(true).setSlave(false)).build();
        assertThat(RoleRequest.decode(wire, ServiceRoleOperateCommand.class).wire()).isSameAs(wire);
        for (String json : List.of("{\"checkStatus\":null}", "{\"checkStatus\":false}", "{\"deliveryId\":4294967296}",
                "{\"checkStatus\":false,\"checkStatus\":true}", "{\"slave\":true}", "{\"serviceRoleType\":\"master\"}")) {
            assertThatThrownBy(() -> RoleRequest.decode(wire.toBuilder().setJsonPayload(json).build(), ServiceRoleOperateCommand.class))
                    .isInstanceOf(RoleRequest.Invalid.class);
        }
        var mismatch = wire.toBuilder().setServiceName("outer").setTypedRole(TypedRole.newBuilder().setServiceName("")).build();
        assertThatThrownBy(() -> RoleRequest.decode(mismatch, ServiceRoleOperateCommand.class)).hasMessage("service_name");
    }

    @Test
    void configurationUsesOneReceiptAndPreservesDynamicValuesAcrossAllThreeEncodings() throws Exception {
        var original = conflict().toBuilder().clearTypedRole().build();
        var expected = RoleRequest.decode(original, GenerateServiceConfigCommand.class);
        var key = ConfigurationReceipts.identify(expected.wire(), expected.command());
        var missing = RoleRequest.decode(original.toBuilder().clearServiceName().setTypedRole(TypedRole.getDefaultInstance()).build(),
                GenerateServiceConfigCommand.class);
        assertThatThrownBy(() -> ConfigurationReceipts.identify(missing.wire(), missing.command())).isInstanceOf(IllegalArgumentException.class);
        var dual = original.toBuilder().setTypedRole(conflict().getTypedRole().toBuilder().setClusterId(5)).build();
        var migrated = dual.toBuilder().clearServiceName().clearServiceRoleName().setJsonPayload("""
                {"hooks":[{"params":{"sequence":[1,false,""]},"action":"fixture"}],
                 "dsCommandIdentity":{"clusterId":5,"serviceInstanceId":17,"commandId":"fence","upgradeId":"upgrade"}}
                """).build();
        for (var request : List.of(dual, migrated)) {
            var decoded = RoleRequest.decode(request, GenerateServiceConfigCommand.class);
            assertThat(ConfigurationReceipts.identify(decoded.wire(), decoded.command())).isEqualTo(key);
            assertThat(decoded.command().getCofigFileMap()).isEqualTo(expected.command().getCofigFileMap()).hasSize(1);
            assertThat(decoded.command().getHooks()).isEqualTo(expected.command().getHooks());
            assertThat(decoded.command().getMyid()).isZero();
        }
    }

    @Test
    void restartIdentityStillBindsTheStopAndRunner() throws Exception {
        String dynamic = """
                "restartTarget":{"serviceInstanceId":17,"hostname":"node","hostCommandId":"task","planDigest":"%s","configure":false,"stopId":"stop"},
                "startRunner":{"program":"control.sh","args":["start"]},"variables":{"extra":"unchanged"}
                """.formatted("a".repeat(64));
        var original = "{\"serviceName\":\"TEST\",\"serviceRoleName\":\"Worker\",\"checkStatus\":false," + dynamic + "}";
        var request = ServiceRoleRequest.newBuilder().setJsonPayload("{" + dynamic + "}").setConfigMapJson("[]")
                .setLogicalCommandId(UUID.randomUUID().toString()).setAttemptId(UUID.randomUUID().toString())
                .setTypedRole(TypedRole.newBuilder().setServiceName("TEST").setServiceRoleName("Worker").setCheckStatus(false))
                .setPayloadDigest(ConfigurationPayloadDigest.sha256(original, "[]")).build();
        var decoded = RoleRequest.decode(request, ServiceRoleOperateCommand.class);
        assertThat(RestartReceipts.identified(decoded.wire(), decoded.command())).isTrue();
        assertThat(decoded.command().getRestartTarget().stopId()).isEqualTo("stop");
        assertThat(decoded.command().getStartRunner().getArgs()).containsExactly("start");
        assertThat(ConfigurationPayloadDigest.sha256(decoded.wire().getJsonPayload(), decoded.wire().getConfigMapJson())).isEqualTo(request.getPayloadDigest());
    }

    @Test
    void allSevenConflictPathsRejectBeforeAnyStrategyReceiptOrFenceAndLogOnlyTheField() throws Exception {
        var request = conflict();
        var calls = new AtomicInteger();
        var migration = mock(DsSchemaMigration.class);
        var journal = mock(DsCommandExecutionJournal.class);
        var receipts = mock(ConfigurationReceipts.class);
        var service = new WorkerCommandGrpcService(migration, journal, new ServiceNodeDeployment(), new OtelCollectorRoleStopVerifier(), 1, receipts) {
            @Override
            ExecResult configure(GenerateServiceConfigCommand command) {
                calls.incrementAndGet();
                throw new AssertionError("configuration executed");
            }
        };
        var logger = (Logger) LoggerFactory.getLogger(WorkerCommandGrpcService.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try (var strategies = mockStatic(ServiceRoleStrategyContext.class); var installers = mockStatic(ServiceLoaderUtil.class)) {
            var replies = new Replies<ExecResultPb>();
            service.installServiceRole(request, replies);
            service.configureServiceRole(request, replies);
            service.startServiceRole(request, replies);
            service.stopServiceRole(request, replies);
            service.restartServiceRole(request, replies);
            service.serviceRoleStatus(request, replies);
            var admission = new Replies<ServiceUpgradeReply>();
            service.inspectServiceInstall(request, admission);
            assertThat(replies.values).hasSize(6).allSatisfy(reply -> {
                assertThat(reply.getExecutionStatus()).isEqualTo(ExecResultPb.ExecutionStatus.REJECTED);
                assertThat(reply.getExecResult()).isFalse();
            });
            assertThat(admission.values).singleElement().satisfies(reply -> assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED));
            strategies.verifyNoInteractions();
            installers.verifyNoInteractions();
            verifyNoInteractions(migration, receipts, journal);
            assertThat(calls).hasValue(0);
            assertThat(logs.list).hasSize(7).allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).isEqualTo("Rejected role field: cluster_id");
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(logs);
            logs.stop();
            service.shutdown();
        }
    }

    private static final class Replies<T> implements StreamObserver<T> {
        final List<T> values = new ArrayList<>();
        public void onNext(T value) {
            values.add(value);
        }
        public void onError(Throwable failure) {
            throw new AssertionError(failure);
        }
        public void onCompleted() {
        }
    }
}
