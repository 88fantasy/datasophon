package com.datasophon.worker.grpc;

import static com.datasophon.common.command.OtelInstall.DIRECTORY;
import static com.datasophon.common.command.OtelInstall.LINK;
import static com.datasophon.common.command.OtelInstall.PACKAGE;
import static com.datasophon.common.command.OtelInstall.ROLE;
import static com.datasophon.common.command.OtelInstall.SERVICE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.common.Constants;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.OtelInstall;
import com.datasophon.common.enums.HookType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.HookConfig;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.PackageStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.DownloadResult;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Md5Utils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.InstallInspectionReply;
import com.datasophon.grpc.api.InstallInspectionRequest;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.worker.strategy.ServiceNodeDeployment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.grpc.stub.StreamObserver;

class InstallReconciliationTest {

    @Test
    void isolatedDefaultInstallerAndPersistentReceipt(@TempDir Path root) throws Exception {
        Path properties = Files.writeString(root.resolve("worker.properties"), "install.path=" + root);
        Path log = root.resolve("worker.log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-DcommonPropertiesLocation=" + properties, "-cp", System.getProperty("java.class.path"),
                InstallReconciliationTest.class.getName(), root.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).withFailMessage(() -> read(log)).isZero();
            assertThat(root.resolve(LINK)).isSymbolicLink();
            assertThat(root.resolve(DIRECTORY).resolve("otelcol-contrib")).hasContent("collector executable");
        } finally {
            process.destroyForcibly();
        }
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (Exception e) {
            return e.getClass().getName();
        }
    }

    // Constants.INSTALL_PATH is process-wide. Run the actual tar, chmod and link operations only under this fixture.
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        assertThat(Path.of(Constants.INSTALL_PATH)).isEqualTo(root);
        Path binary = Files.writeString(root.resolve("otelcol-contrib"), "collector executable");
        Path archive = root.resolve(PACKAGE);
        assertThat(new ProcessBuilder("tar", "-czf", archive.toString(), "-C", root.toString(), "otelcol-contrib").start().waitFor()).isZero();
        String digest = Sha256Utils.sha256Hex(archive);
        String control = "#!/bin/sh\nexit 0\n";
        var packages = mock(PackageStorage.class);
        when(packages.downloadPackageToLocal(PACKAGE)).thenAnswer(call -> {
            var result = new DownloadResult();
            result.setTarget(archive.toString());
            result.setMd5(Md5Utils.md5Hex(archive));
            result.setChange(true);
            return result;
        });
        var metadata = mock(MetaStorage.class);
        doAnswer(call -> {
            MetaStorage.OutputStreamSupplier out = call.getArgument(2);
            out.get().write(control.getBytes(StandardCharsets.UTF_8));
            return null;
        }).when(metadata).downResource(any(), anyString(), any());

        try (var storage = mockStatic(StorageUtils.class)) {
            storage.when(StorageUtils::getPackageStorage).thenReturn(packages);
            storage.when(StorageUtils::getMetaStorage).thenReturn(metadata);
            var request = installRequest(digest, Md5Utils.md5Hex(control));
            var probe = InstallInspectionRequest.newBuilder().setInstall(identity(request)).build();
            var worker = new WorkerCommandGrpcService();
            assertThat(inspect(worker, probe).getReceipt().getStatus()).isEqualTo(CommandReceiptReply.Status.NOT_FOUND);
            assertThat(root.resolve(".install-receipts")).doesNotExist();
            assertThat(install(worker, request)).isTrue();
            worker.shutdown();
            Path home = root.resolve(DIRECTORY);
            var reopened = new WorkerCommandGrpcService() {
                @Override
                ExecResult configure(GenerateServiceConfigCommand command) throws Exception {
                    Path config = Files.createDirectory(home.resolve("config"));
                    Files.writeString(config.resolve("otelcol.yaml"), "service: {}");
                    Files.writeString(config.resolve("otelcol.env"), "ENV=fixture");
                    return ExecResult.success();
                }
            };
            assertThat(install(reopened, request)).isTrue();
            assertThat(install(reopened, request.toBuilder().setAttemptId(UUID.randomUUID().toString()).build())).isFalse();
            assertThat(install(reopened, request.toBuilder().clearPayloadDigest().build())).isFalse();
            var proof = inspect(reopened, probe);
            assertThat(proof.getIdentity()).isEqualTo(probe);
            assertThat(proof.getReceipt().getSucceeded()).isTrue();
            assertThat(proof.getPackageSha256()).isEqualTo(digest);
            assertThat(proof.getInstallDirectory()).isEqualTo(DIRECTORY);
            assertThat(proof.getLinkTarget()).isEqualTo(DIRECTORY);
            assertThat(proof.getFilesMatch()).isTrue();
            assertThat(proof.getPostInstallSucceeded()).isTrue();
            assertThat(inspect(reopened, probe)).isEqualTo(proof);
            assertThat(inspect(reopened, probe.toBuilder().setInstall(identity(request).toBuilder()
                    .setPayloadDigest("0".repeat(64))).build()).getReceipt().getStatus()).isEqualTo(CommandReceiptReply.Status.UNCONFIRMED);

            var config = new GenerateServiceConfigCommand();
            config.setServiceName(SERVICE);
            config.setServiceRoleName(ROLE);
            config.setPackageName(PACKAGE);
            config.setDecompressPackageName(DIRECTORY);
            config.setClusterId(5);
            config.setExpectedPackageSha256(digest);
            config.setInstallCommandId(request.getLogicalCommandId());
            var configRequest = request(config);
            var reply = new Reply<ExecResultPb>();
            reopened.configureServiceRole(configRequest, reply);
            assertThat(reply.value.getExecResult()).isTrue();
            var configured = probe.toBuilder().setConfiguration(identity(configRequest)).build();
            assertThat(inspect(reopened, configured).getConfigurationMatches()).isTrue();
            Files.writeString(home.resolve("config/otelcol.yaml"), "drift");
            assertThat(inspect(reopened, configured).getConfigurationMatches()).isFalse();
            Files.writeString(home.resolve("otelcol-contrib"), "half");
            assertThat(inspect(reopened, probe).getFilesMatch()).isFalse();
            Files.write(home.resolve("otelcol-contrib"), Files.readAllBytes(binary));
            Path link = root.resolve(LINK);
            Files.delete(link);
            Files.createSymbolicLink(link, Files.createDirectory(root.resolve("old")));
            assertThat(inspect(reopened, probe).getLinkTarget()).isEmpty();
            assertThat(Files.readSymbolicLink(link)).isEqualTo(root.resolve("old"));
            Files.delete(link);
            Files.createSymbolicLink(link, home);
            Files.writeString(home.resolve("control.sh"), "changed");
            assertThat(inspect(reopened, probe).getPostInstallSucceeded()).isFalse();
            Path owner = Files.writeString(home.resolve(ServiceNodeDeployment.OWNER_MARKER), "state=RESERVED");
            assertThat(inspect(reopened, probe).hasReceipt()).isFalse();
            assertThat(owner).hasContent("state=RESERVED");
            Files.delete(owner);
            verify(packages, times(1)).downloadPackageToLocal(PACKAGE);
            verify(metadata, times(1)).downResource(any(), anyString(), any());
            var failed = installRequest(digest, "0".repeat(32));
            assertThat(install(reopened, failed)).isFalse();
            var failedPost = inspect(reopened, probe.toBuilder().setInstall(identity(failed)).build());
            assertThat(failedPost.getReceipt().getStatus()).isEqualTo(CommandReceiptReply.Status.COMPLETED);
            assertThat(failedPost.getReceipt().getSucceeded()).isFalse();
            assertThat(failedPost.hasPostInstallSucceeded()).isTrue();
            assertThat(failedPost.getPostInstallSucceeded()).isFalse();
            var wrong = installRequest("f".repeat(64), Md5Utils.md5Hex(control));
            assertThat(install(reopened, wrong)).isFalse();
            assertThat(inspect(reopened, probe.toBuilder().setInstall(identity(wrong)).build()).getPackageSha256()).isEqualTo(digest);
            Files.writeString(root.resolve(".install-receipts").resolve(request.getLogicalCommandId() + ".proof"), "truncated");
            assertThat(inspect(reopened, probe).hasReceipt()).isFalse();
            reopened.shutdown();
        }
    }

    private static ServiceRoleRequest installRequest(String digest, String md5) throws Exception {
        var command = new InstallServiceRoleCommand();
        command.setClusterId(5);
        command.setHostCommandId("role");
        command.setServiceName(SERVICE);
        command.setServiceRoleName(ROLE);
        command.setServiceRoleType(ServiceRoleType.WORKER);
        command.setPackageName(PACKAGE);
        command.setDecompressPackageName(DIRECTORY);
        command.setCreateDecompressDir(true);
        command.setExpectedPackageSha256(digest);
        command.setFrameCode("datacluster-physical");
        command.setMetaPath("0.157.0");
        command.setInstallTarget(new OtelInstall(714, "worker", OtelInstall.VERSION, "c".repeat(64)));
        var hook = new HookConfig();
        hook.setType(HookType.POST_INSTALL);
        hook.setAction("download");
        hook.setParams(Map.of("from", "script/control.sh", "to", "control.sh", "md5", md5));
        command.setHooks(List.of(hook));
        return request(command);
    }

    private static ServiceRoleRequest request(Object command) throws Exception {
        String payload = JacksonUtils.write(command);
        return ServiceRoleRequest.newBuilder().setServiceName(SERVICE).setServiceRoleName(ROLE)
                .setJsonPayload(payload).setConfigMapJson("[]").setLogicalCommandId(UUID.randomUUID().toString())
                .setAttemptId(UUID.randomUUID().toString()).setPayloadDigest(ConfigurationPayloadDigest.sha256(payload, "[]")).build();
    }

    private static CommandReceiptRequest identity(ServiceRoleRequest request) {
        return CommandReceiptRequest.newBuilder().setLogicalCommandId(request.getLogicalCommandId())
                .setAttemptId(request.getAttemptId()).setPayloadDigest(request.getPayloadDigest()).build();
    }

    private static boolean install(WorkerCommandGrpcService worker, ServiceRoleRequest request) {
        var reply = new Reply<ExecResultPb>();
        worker.installServiceRole(request, reply);
        return reply.value.getExecResult();
    }

    private static InstallInspectionReply inspect(WorkerCommandGrpcService worker, InstallInspectionRequest request) {
        var reply = new Reply<InstallInspectionReply>();
        worker.inspectRoleInstall(request, reply);
        return reply.value;
    }

    private static final class Reply<T> implements StreamObserver<T> {
        private T value;
        @Override
        public void onNext(T response) {
            value = response;
        }
        @Override
        public void onError(Throwable failure) {
            throw new AssertionError(failure);
        }
        @Override
        public void onCompleted() {
        }
    }
}
