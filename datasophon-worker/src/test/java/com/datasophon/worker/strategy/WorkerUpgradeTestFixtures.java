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

package com.datasophon.worker.strategy;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeRequest;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.mockito.MockedStatic;

/** Test data and filesystem setup shared by the physical upgrade and installation tests. */
public final class WorkerUpgradeTestFixtures {

    static final String SHA256 = "a".repeat(64);
    public static final String DS_TARGET = "apache-dolphinscheduler-3.4.3-bin";

    private WorkerUpgradeTestFixtures() {
    }

    static ServiceUpgradeRequest.Builder upgradeRequest(ServiceUpgradeOperation operation, String upgradeId, int clusterId, int instanceId) {
        return ServiceUpgradeRequest.newBuilder().setOperation(operation).setUpgradeId(upgradeId)
                .setClusterId(clusterId).setServiceInstanceId(instanceId);
    }

    static Path linkedInstall(Path root, String directory, String link) throws IOException {
        Path source = Files.createDirectory(root.resolve(directory));
        Files.createSymbolicLink(root.resolve(link), source.getFileName());
        return source;
    }

    static void deleteTree(Path root) throws IOException {
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    public static int createTarGz(Path archive, Path directory) throws IOException, InterruptedException {
        return new ProcessBuilder("tar", "-czf", archive.toString(), "-C", directory.getParent().toString(),
                directory.getFileName().toString()).start().waitFor();
    }

    public static String sha256(byte[] bytes) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    // Preserve the exact contents of cmdline, stat and environ, including empty or missing fields.
    static Path procProcess(Path root, long pid, Map<String, String> files) throws IOException {
        Path directory = Files.createDirectory(root.resolve(Long.toString(pid)));
        for (var file : files.entrySet()) {
            Files.writeString(directory.resolve(file.getKey()), file.getValue());
        }
        return directory;
    }

    static Path procProcess(Path root, long pid, Path exe, Path cwd, String cmdline) throws IOException {
        Path directory = procProcess(root, pid, Map.of("cmdline", cmdline));
        Files.createSymbolicLink(directory.resolve("exe"), exe);
        Files.createSymbolicLink(directory.resolve("cwd"), cwd);
        return directory;
    }

    static Properties readProperties(Path path) throws IOException {
        var properties = new Properties();
        try (var input = Files.newInputStream(path)) {
            properties.load(input);
        }
        return properties;
    }

    static void failAtomicMove(MockedStatic<Files> files, Path target, IOException failure) {
        files.when(() -> Files.move(any(Path.class), eq(target), eq(ATOMIC_MOVE), eq(REPLACE_EXISTING))).thenThrow(failure);
    }

    static Process startProbe(Class<?> probe, String... args) throws IOException {
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), probe.getName());
        builder.command().addAll(List.of(args));
        return builder.redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    public static class GlobalLockProbe {

        public static void main(String[] args) throws Exception {
            try (
                    var channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.CREATE,
                            StandardOpenOption.READ, StandardOpenOption.WRITE);
                    var lock = channel.tryLock(0, Long.MAX_VALUE, args.length > 2 && Boolean.parseBoolean(args[2]))) {
                if (lock == null) {
                    System.exit(2);
                }
                if (!"-".equals(args[1])) {
                    Files.createFile(Path.of(args[1]));
                    System.in.read();
                }
            }
        }
    }
}
