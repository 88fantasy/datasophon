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

package com.datasophon.worker.grpc;

import static com.datasophon.grpc.api.CommandReceiptReply.Status.COMPLETED;
import static com.datasophon.grpc.api.CommandReceiptReply.Status.NOT_FOUND;
import static com.datasophon.grpc.api.CommandReceiptReply.Status.RUNNING;
import static com.datasophon.worker.grpc.ConfigurationReceiptFiles.acquire;
import static com.datasophon.worker.grpc.ConfigurationReceiptFiles.active;
import static com.datasophon.worker.grpc.ConfigurationReceiptFiles.present;

import com.datasophon.common.Constants;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.PropertyUtils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ServiceRoleRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Local configuration receipts. No upgrade grant, command fence or raw handler output belongs here. */
final class ConfigurationReceipts {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigurationReceipts.class);
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final String PREFIX = "datasophon.worker.configuration.receipts.";
    private static final CommandReceiptReply UNKNOWN = CommandReceiptReply.getDefaultInstance();
    private final ConfigurationReceiptFiles files;
    private final Clock clock;
    private final Duration retention;
    private final AtomicLong nextSweep = new AtomicLong();

    ConfigurationReceipts() {
        this(Path.of(PropertyUtils.getString(PREFIX + "directory", Path.of(Constants.INSTALL_PATH, ".configuration-receipts").toString())),
                Clock.systemUTC(), Duration.ofDays(PropertyUtils.getInt(PREFIX + "retention-days", 14)));
    }

    ConfigurationReceipts(Path directory, Clock clock, Duration retention) {
        this.files = new ConfigurationReceiptFiles(directory);
        this.clock = clock;
        this.retention = retention.isNegative() || retention.isZero() ? Duration.ofDays(14) : retention;
    }

    record Target(int clusterId, String service, String role, String installDir) {
    }

    record Key(String commandId, String attemptId, String digest, Target target) {
    }

    static Key identify(ServiceRoleRequest request, GenerateServiceConfigCommand command) throws IOException {
        if (!request.hasLogicalCommandId() && !request.hasAttemptId() && !request.hasPayloadDigest()) {
            return null;
        }
        String id = request.getLogicalCommandId();
        String attempt = request.getAttemptId();
        String digest = request.getPayloadDigest();
        if (!valid(id, attempt, digest) || command.getClusterId() == null || command.getClusterId() <= 0
                || request.getServiceName().isBlank() || !request.getServiceName().equals(command.getServiceName())
                || request.getServiceRoleName().isBlank() || !request.getServiceRoleName().equals(command.getServiceRoleName())
                || !digest.equals(ConfigurationPayloadDigest.sha256(request.getJsonPayload(), request.getConfigMapJson()))) {
            throw new IllegalArgumentException("Invalid configuration identity");
        }
        return new Key(id, attempt, digest, new Target(command.getClusterId(), command.getServiceName(),
                command.getServiceRoleName(), command.getDecompressPackageName()));
    }

    static boolean valid(String id, String attempt, String digest) {
        try {
            return UUID.fromString(id).toString().equals(id) && UUID.fromString(attempt).toString().equals(attempt)
                    && DIGEST.matcher(digest).matches();
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    // Preserve the upgrade journal's exit evidence independently of the receipt I/O outcome.
    record Outcome(ExecResultPb reply, boolean exitConfirmed) {
        static Outcome rejected() {
            return new Outcome(ExecResultPb.newBuilder().setExecutionStatus(ExecResultPb.ExecutionStatus.REJECTED)
                    .setExecOut("Configuration rejected").build(), true);
        }

        static Outcome uncertain(String state, boolean exitConfirmed) {
            return new Outcome(ExecResultPb.newBuilder().setExecutionStatus(ExecResultPb.ExecutionStatus.EXECUTION_UNKNOWN)
                    .setExecOut(state).build(), exitConfirmed);
        }

        static Outcome completed(boolean success, boolean exitConfirmed) {
            return new Outcome(ExecResultPb.newBuilder().setExecResult(success)
                    .setExecOut(success ? "configure success" : "Configuration failed").build(), exitConfirmed);
        }
    }

    private record Receipt(String commandId, List<String> attempts, Target target, String digest,
                           CommandReceiptReply.Status status, long timestamp, Boolean succeeded) {
        void write(Path path) throws IOException {
            String checksum = Sha256Utils.sha256Hex(JSON.writeValueAsBytes(this));
            ConfigurationReceiptFiles.publish(path, JSON.writeValueAsBytes(new Envelope(this, checksum)));
        }

        static Receipt read(Path path, String commandId) throws IOException {
            Envelope envelope = JSON.readValue(ConfigurationReceiptFiles.read(path), Envelope.class);
            Receipt r = envelope.receipt();
            if (!commandId.equals(r.commandId) || !Sha256Utils.sha256Hex(JSON.writeValueAsBytes(r)).equals(envelope.checksum())
                    || r.target == null || r.attempts.isEmpty() || r.attempts.stream().anyMatch(a -> !valid(commandId, a, r.digest))
                    || (r.status != RUNNING && r.status != COMPLETED) || (r.status == COMPLETED) != (r.succeeded != null)) {
                throw new IOException("Inconsistent configuration receipt");
            }
            return r;
        }
    }

    private record Envelope(Receipt receipt, String checksum) {
    }

    Outcome execute(Key key, Callable<ExecResult> action) {
        return execute(key, action, true);
    }

    Outcome execute(Key key, Callable<ExecResult> action, boolean allowResend) {
        boolean started = false;
        boolean confirmed = true;
        try {
            var directory = files.directory(true);
            Path guard = directory.resolve(key.commandId + ".lock");
            Path file = directory.resolve(key.commandId + ".json");
            if (present(guard) || present(file)) {
                return duplicate(key, guard, file, allowResend);
            }
            try (var lease = acquire(guard, true)) {
                if (lease == null) {
                    return duplicate(key, guard, file, allowResend);
                }
                var running = new Receipt(key.commandId, List.of(key.attemptId), key.target, key.digest, RUNNING, clock.millis(), null);
                try {
                    running.write(file);
                } catch (IOException | RuntimeException registrationFailed) {
                    // Only the creator can roll back an unpublished admission, strictly before the action.
                    if (!present(file)) {
                        Files.delete(guard);
                        ConfigurationReceiptFiles.sync(directory);
                    }
                    throw registrationFailed;
                }
                started = true;
                confirmed = false;
                ExecResult result = action.call();
                confirmed = result.isSuccess();
                new Receipt(key.commandId, running.attempts, key.target, key.digest, COMPLETED, clock.millis(), confirmed).write(file);
                return Outcome.completed(confirmed, confirmed);
            }
        } catch (Exception failure) {
            LOG.warn("Configuration receipt unavailable ({})", failure.getClass().getSimpleName());
            return started ? Outcome.uncertain("UNCONFIRMED", confirmed) : Outcome.rejected();
        }
    }

    private Outcome duplicate(Key key, Path guard, Path file, boolean allowResend) {
        try {
            boolean busy = active(guard);
            if (!present(file)) {
                // A live creator can still be syncing the initial record. An idle guard is a tombstone.
                return Outcome.uncertain(busy ? "WAITING" : "UNCONFIRMED", true);
            }
            Receipt stored = Receipt.read(file, key.commandId);
            if (!stored.target.equals(key.target) || !stored.digest.equals(key.digest)) {
                return Outcome.rejected();
            }
            if (busy) {
                return Outcome.uncertain(stored.status == RUNNING ? "RUNNING" : "WAITING", true);
            }
            if (stored.status != COMPLETED) {
                return Outcome.uncertain("UNCONFIRMED", true);
            }
            if (!stored.attempts.contains(key.attemptId)) {
                if (!allowResend) {
                    return Outcome.rejected();
                }
                // Explicit resend: commit the new correlation before acknowledging the original result.
                try (var lease = acquire(guard, false)) {
                    if (lease == null || !present(file)) {
                        return Outcome.uncertain("UNCONFIRMED", true);
                    }
                    Receipt current = Receipt.read(file, key.commandId);
                    if (current.status != COMPLETED || !current.target.equals(key.target) || !current.digest.equals(key.digest)
                            || !current.succeeded.equals(stored.succeeded) || current.timestamp != stored.timestamp) {
                        return Outcome.uncertain("UNCONFIRMED", true);
                    }
                    var attempts = new ArrayList<>(current.attempts);
                    if (!attempts.contains(key.attemptId)) {
                        attempts.add(key.attemptId);
                        new Receipt(key.commandId, attempts, stored.target, stored.digest, COMPLETED, stored.timestamp, stored.succeeded).write(file);
                    }
                }
            }
            return Outcome.completed(stored.succeeded, true);
        } catch (IOException | RuntimeException failure) {
            return Outcome.uncertain("UNCONFIRMED", true);
        }
    }

    CommandReceiptReply query(CommandReceiptRequest request) {
        String id = request.getLogicalCommandId();
        if (!valid(id, request.getAttemptId(), request.getPayloadDigest())) {
            return UNKNOWN;
        }
        try {
            Path directory;
            try {
                directory = files.directory(false);
            } catch (NoSuchFileException absent) {
                return CommandReceiptReply.newBuilder().setStatus(NOT_FOUND).build();
            }
            Path guard = directory.resolve(id + ".lock");
            Path file = directory.resolve(id + ".json");
            if (!present(guard)) {
                return present(file) ? UNKNOWN : CommandReceiptReply.newBuilder().setStatus(NOT_FOUND).build();
            }
            if (!present(file)) {
                return UNKNOWN;
            }
            boolean busy = active(guard);
            Receipt stored = Receipt.read(file, id);
            if (!stored.digest.equals(request.getPayloadDigest()) || !stored.attempts.contains(request.getAttemptId())) {
                return UNKNOWN;
            }
            if (busy) {
                return stored.status == RUNNING ? CommandReceiptReply.newBuilder().setStatus(RUNNING).build() : UNKNOWN;
            }
            return stored.status == COMPLETED
                    ? CommandReceiptReply.newBuilder().setStatus(COMPLETED).setSucceeded(stored.succeeded).build()
                    : UNKNOWN;
        } catch (IOException | RuntimeException failure) {
            return UNKNOWN;
        }
    }

    // Run before taking any service-node or command-fence locks.
    void sweepIfDue() {
        long now = clock.millis();
        long due = nextSweep.get();
        if (now >= due && nextSweep.compareAndSet(due, now + Duration.ofHours(1).toMillis())) {
            try {
                cleanup();
            } catch (NoSuchFileException absent) {
                // The first admitted command creates the receipt directory.
            } catch (IOException | RuntimeException failure) {
                LOG.warn("Configuration receipt cleanup deferred ({})", failure.getClass().getSimpleName());
            }
        }
    }

    void cleanup() throws IOException {
        Path directory = files.directory(false);
        long cutoff = clock.instant().minus(retention).toEpochMilli();
        try (var entries = Files.newDirectoryStream(directory, "*.json")) {
            for (Path file : entries) {
                String name = file.getFileName().toString();
                String id = name.substring(0, name.length() - ".json".length());
                try {
                    if (!UUID.fromString(id).toString().equals(id) || !present(file)) {
                        continue;
                    }
                    Receipt stored = Receipt.read(file, id);
                    Path guard = directory.resolve(id + ".lock");
                    if (stored.status == COMPLETED && stored.timestamp < cutoff && present(guard)) {
                        try (var lease = acquire(guard, false)) {
                            if (lease != null && present(file) && stored.equals(Receipt.read(file, id))) {
                                Files.delete(file);
                                ConfigurationReceiptFiles.sync(directory);
                            }
                        }
                    }
                } catch (IOException | RuntimeException uncertain) {
                    // Leave corrupt or unrecognised evidence intact.
                    LOG.warn("Skipped an unreadable configuration receipt ({})", uncertain.getClass().getSimpleName());
                }
            }
        }
    }
}
