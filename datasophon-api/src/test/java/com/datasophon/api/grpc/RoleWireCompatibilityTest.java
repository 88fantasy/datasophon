package com.datasophon.api.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.grpc.api.CommonProto;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.TypedRole;
import com.datasophon.grpc.api.WorkerProto;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;

class RoleWireCompatibilityTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final WorkerCommandClient client = new WorkerCommandClient(null, JSON, null);

    private static ServiceRoleRequest sample(String name) throws IOException {
        try (var stream = RoleWireCompatibilityTest.class.getResourceAsStream("/role-wire/requests.json")) {
            return ServiceRoleRequest.parseFrom(JSON.readTree(stream).required(name).binaryValue());
        }
    }

    private static Descriptors.FileDescriptor baseline() throws Exception {
        try (var stream = RoleWireCompatibilityTest.class.getResourceAsStream("/role-wire/worker-7af2b761.pb")) {
            var files = FileDescriptorSet.parseFrom(stream);
            return Descriptors.FileDescriptor.buildFrom(files.getFileList().stream().filter(file -> file.getName().equals("worker.proto"))
                    .findFirst().orElseThrow(), new Descriptors.FileDescriptor[]{CommonProto.getDescriptor()});
        }
    }

    @Test
    void baselineNumbersPresenceAndRpcSignaturesAreFrozen() throws Exception {
        var old = baseline();
        assertThat(WorkerProto.getDescriptor().toProto().getServiceList()).isEqualTo(old.toProto().getServiceList());
        var request = ServiceRoleRequest.getDescriptor();
        assertThat(request.getFields()).hasSize(8);
        for (var field : old.findMessageTypeByName("ServiceRoleRequest").getFields()) {
            var current = request.findFieldByNumber(field.getNumber());
            assertThat(current.getJsonName()).isEqualTo(field.getJsonName());
            assertThat(current.toProto().toBuilder().clearJsonName().build()).isEqualTo(field.toProto().toBuilder().clearJsonName().build());
            assertThat(current.hasPresence()).isEqualTo(field.getNumber() >= 5);
        }
        assertThat(request.findFieldByNumber(8).getMessageType()).isSameAs(TypedRole.getDescriptor());
        var fields = TypedRole.getDescriptor().getFields();
        assertThat(fields).allMatch(Descriptors.FieldDescriptor::hasOptionalKeyword);
        assertThat(fields).extracting(Descriptors.FieldDescriptor::getJsonName).containsExactly(
                "serviceName", "serviceRoleName", "clusterId", "frameCode", "packageName", "decompressPackageName", "createDecompressDir",
                "upgradeId", "expectedPackageSha256", "metaPath", "hostCommandId", "serviceRoleType", "deliveryId", "normalSize",
                "packageMd5", "normalPkgDir", "myid", "installCommandId", "serviceRoleInstanceId", "commandType", "slave", "masterHost",
                "managerHost", "enableRangerPlugin", "enableKerberos", "times", "checkStatus", "verifyStableHealth");
        for (int i = 0; i < fields.size(); i++) {
            assertThat(fields.get(i).getNumber()).isEqualTo(i + 1);
        }
    }

    @Test
    void fixedBytesDistinguishAbsentAndExplicitDefaultsAndPreserveUnknowns() throws Exception {
        var empty = sample("empty");
        assertThat(empty.hasTypedRole() || empty.hasLogicalCommandId() || empty.hasAttemptId() || empty.hasPayloadDigest()).isFalse();
        assertThat(sample("legacy").getTypedRole().hasCheckStatus()).isFalse();
        var typed = sample("typedOnly").getTypedRole();
        assertThat(typed.hasCheckStatus() && typed.hasCreateDecompressDir() && typed.hasClusterId()
                && typed.hasFrameCode() && typed.hasDeliveryId() && typed.hasTimes()).isTrue();
        assertThat(typed.getFrameCode()).isEmpty();
        assertThat(typed.getCheckStatus()).isFalse();
        assertThat(typed.getClusterId()).isZero();
        assertThat(typed.getDeliveryId()).isZero();
        assertThat(typed.hasUpgradeId()).isFalse();
        var legacy = sample("legacyZero");
        assertThat(legacy.getUnknownFields().getField(99).getVarintList()).containsExactly(7L);
        assertThat(JSON.readTree(legacy.getJsonPayload()).at("/variables/extra").textValue()).isEqualTo("value");
        ReflectionTestUtils.setField(client, "typedRoleRequestEnabled", true);
        var dual = client.encodeRole(legacy);
        assertThat(dual.getTypedRole()).isEqualTo(typed);
        assertThat(dual.toBuilder().clearTypedRole().build()).isEqualTo(legacy);
    }

    @Test
    void oldDescriptorReadsDualWriteAndRollbackIsByteIdentical() throws Exception {
        var legacy = sample("identified");
        assertThat(client.encodeRole(legacy).toByteArray()).isEqualTo(legacy.toByteArray());
        ReflectionTestUtils.setField(client, "typedRoleRequestEnabled", true);
        var dual = client.encodeRole(legacy);
        assertThat(dual.toByteArray()).isEqualTo(sample("dual").toByteArray());
        var descriptor = baseline().findMessageTypeByName("ServiceRoleRequest");
        var old = DynamicMessage.parseFrom(descriptor, dual.toByteArray());
        assertThat(old.getAllFields()).isEqualTo(DynamicMessage.parseFrom(descriptor, legacy.toByteArray()).getAllFields());
        assertThat(old.getUnknownFields().hasField(8)).isTrue();
        assertThat(ConfigurationCommand.digest(dual)).isEqualTo(legacy.getPayloadDigest());
        assertThat(JSON.readTree(dual.getConfigMapJson()).at("/0/configs/0/value/nested")).isEqualTo(JSON.valueToTree(List.of(1, false, "")));
        assertThat(JSON.readValue(dual.getJsonPayload(), GenerateServiceConfigCommand.class).getDsCommandIdentity())
                .isEqualTo(new DsCommandIdentity(5, 17, "upgrade", "fence"));
        ReflectionTestUtils.setField(client, "typedRoleRequestEnabled", false);
        assertThat(client.encodeRole(dual).toByteArray()).isEqualTo(legacy.toByteArray());
    }

    @Test
    void numericProjectionDoesNotTruncateOrCoerceInvalidValues() {
        ReflectionTestUtils.setField(client, "typedRoleRequestEnabled", true);
        var snapshot = ServiceRoleRequest.newBuilder().setJsonPayload("""
                {"deliveryId":9223372036854775807,"normalSize":0,"enableKerberos":false,"slave":false}
                """).build();
        assertThat(client.encodeRole(snapshot).getTypedRole()).isEqualTo(TypedRole.newBuilder().setDeliveryId(Long.MAX_VALUE)
                .setNormalSize(0).setEnableKerberos(false).setSlave(false).build());
        for (String invalid : List.of("{\"clusterId\":4294967296}", "{\"checkStatus\":\"false\"}", "{\"times\":1.5}")) {
            assertThatThrownBy(() -> client.encodeRole(snapshot.toBuilder().setJsonPayload(invalid).build()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void recoveryFenceIsIndependentOfDirectoryAndReceiptIdentity() throws Exception {
        ReflectionTestUtils.setField(client, "typedRoleRequestEnabled", true);
        var dual = client.encodeRole(sample("recovery"));
        assertThat(dual.hasLogicalCommandId()).isFalse();
        assertThat(dual.getTypedRole().hasUpgradeId()).isFalse();
        assertThat(dual.getTypedRole().getCommandType()).isEqualTo("STOP");
        var command = JSON.readValue(dual.getJsonPayload(), ServiceRoleOperateCommand.class);
        assertThat(command.getDsCommandIdentity()).isEqualTo(new DsCommandIdentity(5, 17, "upgrade", "recovery"));
        assertThat(command.getStopRunner().getArgs()).containsExactly("stop");
    }

    @Test
    void frozenConfigurationExcludesMasterOnlyFieldsAndSurvivesCommandMutation() {
        var command = new GenerateServiceConfigCommand();
        command.setServiceName("RoleService");
        command.setServiceRoleName("Role");
        command.setFrameCode("");
        command.setClusterId(7);
        command.setHostCommandId("host-step");
        command.setServiceInstanceId(11);
        command.setCreateDecompressDir(false);
        var frozen = ConfigurationCommand.snapshot(JSON, "worker", command);
        command.setClusterId(8);
        ReflectionTestUtils.setField(client, "typedRoleRequestEnabled", true);
        var request = client.encodeRole(frozen.request());
        assertThat(request.getTypedRole()).isEqualTo(TypedRole.newBuilder().setServiceName("RoleService")
                .setServiceRoleName("Role").setClusterId(7).setCreateDecompressDir(false).setFrameCode("").build());
        assertThat(request.getJsonPayload()).doesNotContain("hostCommandId", "serviceInstanceId");
    }
}
