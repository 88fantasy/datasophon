package com.datasophon.worker.grpc;

import static com.datasophon.common.command.OtelInstall.DIRECTORY;
import static com.datasophon.common.command.OtelInstall.LINK;
import static com.datasophon.common.command.OtelInstall.SERVICE;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.OtelInstall;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.FileUtils;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.InstallInspectionReply;
import com.datasophon.grpc.api.InstallInspectionRequest;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.worker.grpc.ConfigurationReceipts.Key;
import com.datasophon.worker.handler.InstallServiceHandler;
import com.datasophon.worker.strategy.ServiceNodeDeployment;
import com.datasophon.worker.utils.ActionOutcome;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Callable;

/** Ordinary installs have a separate tombstone namespace. Queries accept identities, never user-supplied paths. */
final class InstallReceipts {
    private final Path root;
    private final ConfigurationReceiptFiles files;
    private final ConfigurationReceipts receipts;
    private final ConfigurationReceipts configurations;
    private final ServiceNodeDeployment deployment;

    InstallReceipts(Path root, ConfigurationReceipts configurations, ServiceNodeDeployment deployment) {
        this.root = root.toAbsolutePath().normalize();
        Path directory = root.resolve(".install-receipts");
        this.files = new ConfigurationReceiptFiles(directory);
        this.receipts = new ConfigurationReceipts(directory, Clock.systemUTC(), Duration.ofDays(14));
        this.configurations = configurations;
        this.deployment = deployment;
    }

    static Key identify(ServiceRoleRequest request, InstallServiceRoleCommand command) throws IOException {
        if (!request.hasLogicalCommandId() && !request.hasAttemptId() && !request.hasPayloadDigest() && command.getInstallTarget() == null) {
            return null;
        }
        if (!ConfigurationReceipts.valid(request.getLogicalCommandId(), request.getAttemptId(), request.getPayloadDigest())
                || command.getInstallTarget() == null || !command.getInstallTarget().accepts(command)
                || !request.getServiceName().equals(command.getServiceName()) || !request.getServiceRoleName().equals(command.getServiceRoleName())
                || !"[]".equals(request.getConfigMapJson())
                || !request.getPayloadDigest().equals(ConfigurationPayloadDigest.sha256(request.getJsonPayload(), request.getConfigMapJson()))) {
            throw new IllegalArgumentException("Invalid installation identity");
        }
        return new Key(request.getLogicalCommandId(), request.getAttemptId(), request.getPayloadDigest(),
                new ConfigurationReceipts.Target(command.getClusterId(), SERVICE, OtelInstall.ROLE, DIRECTORY));
    }

    private record Proof(String command, String attempt, String digest, String archive, String binary, String controlMd5, boolean succeeded) {
    }

    private record Envelope(Proof proof, String checksum) {
    }

    ExecResult execute(Key key, InstallServiceRoleCommand command, InstallServiceHandler handler, Callable<ActionOutcome> install) {
        if (handler.getClass() != InstallServiceHandler.class || Files.isSymbolicLink(root.resolve(DIRECTORY))) {
            return ExecResult.error("Unsupported installer or target");
        }
        var outcome = receipts.execute(key, () -> {
            ExecResult result = install.call().result();
            var proof = new Proof(key.commandId(), key.attemptId(), key.digest(), handler.getMeasuredPackageSha256(),
                    handler.getPackagedBinarySha256(), (String) command.getHooks().getFirst().getParams().get("md5"), result.isSuccess());
            var envelope = new Envelope(proof, Sha256Utils.sha256Hex(JacksonUtils.write(proof)));
            ConfigurationReceiptFiles.publish(files.directory(false).resolve(key.commandId() + ".proof"),
                    JacksonUtils.write(envelope).getBytes(StandardCharsets.UTF_8));
            return result;
        }, false);
        ExecResultPb reply = outcome.reply();
        return reply.getExecResult() ? ExecResult.success("installed") : ExecResult.error("Install requires inspection");
    }

    void recordConfiguration(Key key, String installId) throws IOException {
        String digest = configurationDigest(installId + key.digest());
        ConfigurationReceiptFiles.publish(files.directory(false).resolve(key.commandId() + ".config"), digest.getBytes(StandardCharsets.UTF_8));
    }

    private String configurationDigest(String payload) throws IOException {
        Path dir = root.resolve(DIRECTORY).resolve("config");
        if (!Files.isDirectory(dir.getParent(), NOFOLLOW_LINKS) || !Files.isDirectory(dir, NOFOLLOW_LINKS)) {
            throw new IOException("Missing configuration directory");
        }
        return Sha256Utils.sha256Hex(payload + digest(dir.resolve("otelcol.yaml")) + digest(dir.resolve("otelcol.env")));
    }

    private static String digest(Path file) throws IOException {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) == 0) {
            throw new IOException("Missing installation file");
        }
        try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            return Sha256Utils.sha256Hex(input);
        }
    }

    InstallInspectionReply inspect(InstallInspectionRequest request) {
        CommandReceiptRequest id = request.getInstall();
        CommandReceiptReply receipt = receipts.query(id);
        var reply = InstallInspectionReply.newBuilder().setIdentity(request).setReceipt(receipt);
        if (receipt.getStatus() != CommandReceiptReply.Status.COMPLETED) {
            return reply.build();
        }
        try {
            Path file = files.directory(false).resolve(id.getLogicalCommandId() + ".proof");
            if (!ConfigurationReceiptFiles.present(file)) {
                return InstallInspectionReply.getDefaultInstance();
            }
            Envelope envelope = JacksonUtils.read(new String(ConfigurationReceiptFiles.read(file), StandardCharsets.UTF_8), Envelope.class);
            Proof proof = envelope.proof();
            if (!Sha256Utils.constantTimeEquals(envelope.checksum(), Sha256Utils.sha256Hex(JacksonUtils.write(proof)))
                    || !id.getLogicalCommandId().equals(proof.command()) || !id.getAttemptId().equals(proof.attempt())
                    || !id.getPayloadDigest().equals(proof.digest()) || proof.succeeded() != receipt.getSucceeded()
                    || !Sha256Utils.isValidHex(proof.archive())) {
                return InstallInspectionReply.getDefaultInstance();
            }
            return deployment.inspectOrdinaryInstall(SERVICE, DIRECTORY, proof.archive(), () -> {
                measure(proof, reply);
                if (request.hasConfiguration()) {
                    reply.setConfigurationMatches(configurationMatches(id.getLogicalCommandId(), request.getConfiguration()));
                }
                return reply.build();
            });
        } catch (Exception unavailable) {
            return InstallInspectionReply.getDefaultInstance();
        }
    }

    private boolean configurationMatches(String installId, CommandReceiptRequest id) {
        var receipt = configurations.query(id);
        if (receipt.getStatus() != CommandReceiptReply.Status.COMPLETED || !receipt.getSucceeded()) {
            return false;
        }
        try {
            Path file = files.directory(false).resolve(id.getLogicalCommandId() + ".config");
            return ConfigurationReceiptFiles.present(file)
                    && Sha256Utils.constantTimeEquals(new String(ConfigurationReceiptFiles.read(file), StandardCharsets.UTF_8),
                            configurationDigest(installId + id.getPayloadDigest()));
        } catch (IOException missing) {
            return false;
        }
    }

    private void measure(Proof proof, InstallInspectionReply.Builder reply) throws IOException {
        Path target = root.resolve(DIRECTORY);
        Path link = root.resolve(LINK);
        reply.setPackageSha256(proof.archive()).setFilesMatch(false).setPostInstallSucceeded(false);
        if (!Files.isDirectory(target, NOFOLLOW_LINKS)) {
            return;
        }
        reply.setInstallDirectory(DIRECTORY);
        if (Files.isSymbolicLink(link)) {
            Path destination = root.resolve(Files.readSymbolicLink(link)).normalize();
            if (destination.equals(target) && Files.isSameFile(link, target)) {
                reply.setLinkTarget(DIRECTORY);
            }
        }
        Path binary = target.resolve("otelcol-contrib");
        if (Files.isExecutable(binary) && Files.isRegularFile(binary, NOFOLLOW_LINKS) && Files.size(binary) > 0) {
            reply.setFilesMatch(Sha256Utils.constantTimeEquals(proof.binary(), digest(binary)));
        }
        Path control = target.resolve("control.sh");
        reply.setPostInstallSucceeded(proof.succeeded() && Files.isRegularFile(control, NOFOLLOW_LINKS)
                && Files.isExecutable(control) && proof.controlMd5().equalsIgnoreCase(FileUtils.md5(control.toFile())));
    }
}
