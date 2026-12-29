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

package com.datasophon.api.service.upgrade;

import static com.datasophon.api.service.upgrade.UpgradeAdmissionFixture.host;
import static com.datasophon.api.service.upgrade.UpgradeTestFixtures.baseAttempt;
import static com.datasophon.api.service.upgrade.UpgradeTestFixtures.dsSchemaReply;
import static com.datasophon.api.service.upgrade.UpgradeTestFixtures.serviceRole;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.impl.DsMigrationAdapter;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ArchInfo;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class DsMigrationAdapterTest {

    private static final String ID = "ds-accept";
    private static final String TARGET_DIR = "apache-dolphinscheduler-3.4.3-bin";
    private static final String PACKAGE = TARGET_DIR + ".tar.gz";
    private static final String SHA256 = "a".repeat(64);
    private static final String FINGERPRINT = "b".repeat(64);

    private final WorkerCallAdapter workers = mock(WorkerCallAdapter.class);
    private final ServiceMigrationAdapter.OperationRecorder recorder = mock(ServiceMigrationAdapter.OperationRecorder.class);
    private final ServiceUpgradeAttemptEntity attempt = targetAttempt();

    @Test
    void springUsesHostArchitectureBeforeCommonPackage() {
        var hosts = mock(ClusterHostService.class);
        when(hosts.getClusterHostByHostname("node-a")).thenReturn(host("node-a", "aarch64"));
        var target = role("node-a", PACKAGE);
        target.setArchInfoMap(Map.of("common", arch("fallback.tar.gz"), "aarch64", arch(PACKAGE)));
        when(workers.executeServiceUpgrade(eq("node-a"), any(), eq(60L)))
                .thenReturn(dsSchemaReply(ID, ServiceUpgradeResult.SCHEMA_VERIFIED, FINGERPRINT, SHA256));

        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(WorkerCallAdapter.class, () -> workers);
            context.registerBean(ClusterHostService.class, () -> hosts);
            context.register(DsMigrationAdapter.class);
            context.refresh();
            context.getBean(DsMigrationAdapter.class).verifyPostMigration(attempt, List.of(target), null, recorder);
        }

        var captor = ArgumentCaptor.forClass(ServiceUpgradeRequest.class);
        verify(workers).executeServiceUpgrade(eq("node-a"), captor.capture(), eq(60L));
        assertThat(captor.getValue().getTargetPackage()).isEqualTo(PACKAGE);
    }

    @Test
    void commonPackageIsSentWithEveryRequiredVerificationField() {
        var adapter = new DsMigrationAdapter(workers);
        var reply = dsSchemaReply(ID, ServiceUpgradeResult.SCHEMA_VERIFIED, FINGERPRINT, SHA256);
        when(workers.executeServiceUpgrade(eq("node-a"), any(), eq(60L))).thenReturn(reply);

        adapter.verifyPostMigration(attempt, List.of(role("node-a", PACKAGE)), null, recorder);

        var captor = ArgumentCaptor.forClass(ServiceUpgradeRequest.class);
        verify(workers).executeServiceUpgrade(eq("node-a"), captor.capture(), eq(60L));
        var request = captor.getValue();
        assertThat(request.getOperation()).isEqualTo(ServiceUpgradeOperation.VERIFY_SCHEMA);
        assertThat(request.getServiceName()).isEqualTo("DS");
        assertThat(request.getUpgradeId()).isEqualTo(ID);
        assertThat(request.getClusterId()).isEqualTo(5);
        assertThat(request.getServiceInstanceId()).isEqualTo(17);
        assertThat(request.getTargetPackage()).isEqualTo(PACKAGE);
        assertThat(request.getTargetInstallDir()).isEqualTo(TARGET_DIR);
        assertThat(request.getTargetVersion()).isEqualTo("3.4.3");
        assertThat(request.getTargetPackageSha256()).isEqualTo(SHA256);
        assertThat(request.getExpectedSchemaFingerprint()).isEqualTo(FINGERPRINT);
        verify(recorder).record(ID, "ACCEPTANCE_SCHEMA_VERIFY", "node-a", null, "SCHEMA_VERIFIED", reply);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "../ds.tar.gz", "bad/package", ".hidden", "other.tar.gz"})
    void invalidOrConflictingPackageOnLastHostBlocksAllVerification(String packageName) {
        var hosts = mock(ClusterHostService.class);
        when(hosts.getClusterHostByHostname("node-a")).thenReturn(host("node-a", "x86_64"));
        when(hosts.getClusterHostByHostname("node-b")).thenReturn(host("node-b", "aarch64"));
        var last = role("node-b", PACKAGE);
        last.setArchInfoMap(Map.of("common", arch(PACKAGE), "aarch64", arch(packageName)));

        assertRejected(new DsMigrationAdapter(workers, hosts), List.of(role("node-a", PACKAGE), last), "node-b");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-host", "blank-architecture", "missing-map", "no-match", "wrong-directory", "long-name"})
    void hostAndPackageMustResolveToPinnedDirectory(String scenario) {
        var hosts = mock(ClusterHostService.class);
        var target = role("node-a", PACKAGE);
        if (!"missing-host".equals(scenario)) {
            when(hosts.getClusterHostByHostname("node-a"))
                    .thenReturn(host("node-a", "blank-architecture".equals(scenario) ? " " : "x86_64"));
        }
        switch (scenario) {
            case "missing-map" -> target.setArchInfoMap(null);
            case "no-match" -> target.setArchInfoMap(Map.of("aarch64", arch(PACKAGE)));
            case "wrong-directory" -> target.getArchInfoMap().get("common").setDecompressPackageName("other");
            case "long-name" -> target.getArchInfoMap().get("common").setPackageName("a".repeat(257));
        }

        assertRejected(new DsMigrationAdapter(workers, hosts), List.of(target), "node-a");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void constructorWithoutHostsCannotGuessArchitecture(boolean hasCommon) {
        var target = role("node-a", PACKAGE);
        target.setArchInfoMap(hasCommon ? Map.of("common", arch(PACKAGE), "x86_64", arch(PACKAGE))
                : Map.of("x86_64", arch(PACKAGE)));
        assertRejected(new DsMigrationAdapter(workers), List.of(target), "node-a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"directory", "version", "digest", "fingerprint"})
    void incompleteVerificationFieldsNeverReachWorker(String field) {
        var target = role("node-a", PACKAGE);
        switch (field) {
            case "directory" -> {
                attempt.setTargetInstallDir("../ds");
                target.getArchInfoMap().get("common").setDecompressPackageName("../ds");
            }
            case "version" -> attempt.setTargetProgramVersion("3.4");
            case "digest" -> attempt.setTargetPackageSha256(null);
            case "fingerprint" -> attempt.setSchemaFingerprint("invalid");
        }
        assertRejected(new DsMigrationAdapter(workers), List.of(target), "node-a");
    }

    @Test
    void sourceInspectionsAndQuiescenceCarryTheirOperationSpecificFields() {
        var adapter = new DsMigrationAdapter(workers);
        var master = role("node-a", PACKAGE);
        String sourceDir = "apache-dolphinscheduler-3.4.1-bin";
        attempt.setCurrentInstallDir(sourceDir);
        attempt.setSourceProgramVersion("3.4.1");
        attempt.setSourceSchemaVersion("3.4.1");
        var reply = dsSchemaReply(ID, ServiceUpgradeResult.SCHEMA_VERSION_READ, FINGERPRINT, SHA256)
                .toBuilder().setSchemaVersion("3.4.1").build();
        when(workers.executeServiceUpgrade(eq("node-a"), any(), eq(60L))).thenReturn(reply);

        adapter.inspectBeforeMutation("node-a", ID, 5, 17, sourceDir, "3.4.1", null, null);
        adapter.verifySourceBeforeMutation(attempt, master, null, recorder);
        adapter.verifyRollbackSource(attempt, master, null);
        adapter.verifyQuiescence(attempt, master, null);

        var requests = ArgumentCaptor.forClass(ServiceUpgradeRequest.class);
        verify(workers, times(4)).executeServiceUpgrade(eq("node-a"), requests.capture(), eq(60L));
        assertThat(requests.getAllValues()).extracting(ServiceUpgradeRequest::getOperation)
                .containsExactly(ServiceUpgradeOperation.INSPECT_SCHEMA, ServiceUpgradeOperation.INSPECT_SCHEMA,
                        ServiceUpgradeOperation.INSPECT_SCHEMA, ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE);
        assertThat(requests.getAllValues()).allSatisfy(request -> {
            assertThat(request.getUpgradeId()).isEqualTo(ID);
            assertThat(request.getClusterId()).isEqualTo(5);
            assertThat(request.getServiceInstanceId()).isEqualTo(17);
            assertThat(request.getCurrentInstallDir()).isEqualTo(sourceDir);
            assertThat(request.getSourceProgramVersion()).isEqualTo("3.4.1");
        });
        assertThat(requests.getAllValues()).extracting(ServiceUpgradeRequest::getExpectedSchemaFingerprint)
                .containsExactly("", FINGERPRINT, FINGERPRINT, FINGERPRINT);
        assertThat(requests.getValue().getTargetPackageSha256()).isEqualTo(SHA256);
        assertThat(requests.getValue().hasSchemaMutationDispatched()).isTrue();
        assertThat(requests.getValue().getSchemaMutationDispatched()).isFalse();
    }

    private void assertRejected(DsMigrationAdapter adapter, List<ServiceRoleInfo> targets, String hostname) {
        assertThatThrownBy(() -> adapter.verifyPostMigration(attempt, targets, null, recorder))
                .isInstanceOf(BusinessException.class);
        verify(recorder).record(ID, "ACCEPTANCE_SCHEMA_VERIFY", hostname, null, "INDETERMINATE", null);
        verifyNoInteractions(workers);
    }

    private static ServiceUpgradeAttemptEntity targetAttempt() {
        var attempt = baseAttempt(ID, 5, 17);
        attempt.setTargetInstallDir(TARGET_DIR);
        attempt.setTargetProgramVersion("3.4.3");
        attempt.setTargetPackageSha256(SHA256);
        attempt.setSchemaFingerprint(FINGERPRINT);
        return attempt;
    }

    private static ServiceRoleInfo role(String hostname, String packageName) {
        var role = serviceRole("MasterServer", hostname, ServiceRoleType.MASTER);
        role.setArchInfoMap(Map.of("common", arch(packageName)));
        return role;
    }

    private static ArchInfo arch(String packageName) {
        var arch = new ArchInfo();
        arch.setPackageName(packageName);
        arch.setDecompressPackageName(TARGET_DIR);
        return arch;
    }
}
