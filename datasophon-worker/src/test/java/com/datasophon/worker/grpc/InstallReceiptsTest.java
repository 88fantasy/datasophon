package com.datasophon.worker.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.OtelInstall;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.TypedRole;

import java.util.UUID;

import org.junit.jupiter.api.Test;

class InstallReceiptsTest {
    @Test
    void originalInstallIdentitySurvivesTypedOnlyAndDualEncoding() throws Exception {
        String dynamic = """
                "installTarget":{"serviceInstanceId":17,"hostname":"node","version":"0.157.0","configurationDigest":"%s"},
                "hooks":[{"type":"POST_INSTALL","action":"download","params":{"from":"script/control.sh","to":"control.sh","md5":"%s"}}]
                """.formatted("c".repeat(64), "d".repeat(32));
        String payload = """
                {"serviceName":"OTELCOLLECTOR","serviceRoleName":"OtelCollector","clusterId":5,"hostCommandId":"host",
                "serviceRoleType":"worker","createDecompressDir":true,"packageName":"%s",
                "decompressPackageName":"%s","expectedPackageSha256":"%s",%s}
                """.formatted(OtelInstall.PACKAGE, OtelInstall.DIRECTORY, "a".repeat(64), dynamic);
        var request = ServiceRoleRequest.newBuilder().setServiceName(OtelInstall.SERVICE).setServiceRoleName(OtelInstall.ROLE)
                .setJsonPayload(payload).setConfigMapJson("[]").setLogicalCommandId(UUID.randomUUID().toString())
                .setAttemptId(UUID.randomUUID().toString()).setPayloadDigest(ConfigurationPayloadDigest.sha256(payload, "[]")).build();
        var typed = TypedRole.newBuilder().setServiceName(OtelInstall.SERVICE).setServiceRoleName(OtelInstall.ROLE)
                .setClusterId(5).setHostCommandId("host").setServiceRoleType("worker").setCreateDecompressDir(true)
                .setPackageName(OtelInstall.PACKAGE).setDecompressPackageName(OtelInstall.DIRECTORY).setExpectedPackageSha256("a".repeat(64));
        var dual = request.toBuilder().setTypedRole(typed).build();
        var migrated = dual.toBuilder().setJsonPayload("{" + dynamic + "}").build();
        var expected = identify(request);
        assertThat(expected).isNotNull();
        assertThat(identify(dual)).isEqualTo(expected);
        assertThat(identify(migrated)).isEqualTo(expected);
        var changed = migrated.toBuilder().setTypedRole(typed.setHostCommandId("different")).build();
        assertThatThrownBy(() -> identify(changed)).isInstanceOf(IllegalArgumentException.class);
    }

    private static ConfigurationReceipts.Key identify(ServiceRoleRequest request) throws Exception {
        var decoded = RoleRequest.decode(request, InstallServiceRoleCommand.class);
        return InstallReceipts.identify(decoded.wire(), decoded.command());
    }
}
