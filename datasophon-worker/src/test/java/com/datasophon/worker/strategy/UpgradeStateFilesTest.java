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

import static com.datasophon.worker.strategy.WorkerUpgradeTestFixtures.SHA256;
import static com.datasophon.worker.strategy.WorkerUpgradeTestFixtures.failAtomicMove;
import static com.datasophon.worker.strategy.WorkerUpgradeTestFixtures.readProperties;
import static com.datasophon.worker.strategy.WorkerUpgradeTestFixtures.sha256;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class UpgradeStateFilesTest {

    @TempDir
    Path root;

    private Path path;
    private DsSchemaReceiptStore store;
    private final DsSchemaReceiptStore.Receipt receipt = new DsSchemaReceiptStore.Receipt(
            "upgrade", 5, 17, "MIGRATE_SCHEMA", "f".repeat(64), "", "", "3.4.3",
            "café-旧.tar.gz", SHA256, "IN_PROGRESS", true, false, 42L, 1735000000123L,
            Set.of(new DsSchemaMigration.ProcessIdentity(42L, 1735000000123L)), "");

    @BeforeEach
    void setUp() throws Exception {
        store = new DsSchemaReceiptStore(root);
        path = root.resolve(".ds-schema-upgrades").resolve(sha256("upgrade".getBytes(StandardCharsets.UTF_8)) + ".properties");
    }

    @Test
    void historicalReceiptKeepsEncodingMissingFieldsAndOriginalProcessIdentity() throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, """
                upgradeId=upgrade
                clusterId=5
                serviceInstanceId=17
                operation=MIGRATE_SCHEMA
                fingerprint=%s
                targetVersion=3.4.3
                targetPackage=café-\\u65E7.tar.gz
                packageSha256=%s
                state=IN_PROGRESS
                scriptStarted=true
                pid=42
                processStartEpochMillis=1735000000123
                """.formatted("f".repeat(64), "a".repeat(64)), StandardCharsets.ISO_8859_1);

        assertThat(store.read("upgrade")).isEqualTo(receipt);
    }

    @ParameterizedTest
    @EnumSource(value = UpgradeStateFiles.class, mode = EnumSource.Mode.EXCLUDE, names = "RECEIPT")
    void unsupportedAtomicMoveMustPreservePreviousState(UpgradeStateFiles protocol) throws Exception {
        Path target = Files.writeString(root.resolve(protocol.name() + ".properties"), "state=previous");
        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            failAtomicMove(files, target, new AtomicMoveNotSupportedException("temp", "target", "unsupported"));
            assertThatThrownBy(() -> protocol.store(target, receipt.toProperties())).isInstanceOf(AtomicMoveNotSupportedException.class);
        }
        assertThat(Files.readString(target)).isEqualTo("state=previous");
        try (var paths = Files.walk(root)) {
            assertThat(paths).noneMatch(file -> file.toString().endsWith(".tmp"));
        }
    }

    @Test
    void onlySchemaReceiptCanFallBackFromUnsupportedAtomicMove() throws Exception {
        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            failAtomicMove(files, path, new AtomicMoveNotSupportedException("temp", "target", "unsupported"));
            store.write(receipt);
            files.verify(() -> Files.move(any(Path.class), eq(path), eq(REPLACE_EXISTING)));
        }
        assertThat(store.read("upgrade")).isEqualTo(receipt);
        assertThat(Files.getPosixFilePermissions(path)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.getPosixFilePermissions(path.getParent())).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        assertThat(readProperties(path)).isEqualTo(receipt.toProperties());
        try (var paths = Files.walk(root)) {
            assertThat(paths).noneMatch(file -> file.toString().endsWith(".tmp"));
        }
    }

    @Test
    void ordinaryMoveFailureKeepsPreviousReceiptAndCleansTemporaryFile() throws Exception {
        store.write(receipt);
        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            failAtomicMove(files, path, new IOException("disk error"));
            assertThatThrownBy(() -> store.write(receipt.withState("COMPLETED", true))).hasMessage("disk error");
        }
        assertThat(store.read("upgrade")).isEqualTo(receipt);
        try (var paths = Files.list(path.getParent())) {
            assertThat(paths).containsExactly(path);
        }
    }
}
