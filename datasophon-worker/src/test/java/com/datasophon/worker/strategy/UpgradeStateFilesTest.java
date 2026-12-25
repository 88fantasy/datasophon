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
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import com.datasophon.common.utils.Sha256Utils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Properties;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UpgradeStateFilesTest {

    @TempDir
    Path root;

    private Path receiptPath() {
        return root.resolve(".ds-schema-upgrades").resolve(Sha256Utils.sha256Hex("upgrade".getBytes(StandardCharsets.UTF_8)) + ".properties");
    }

    private DsSchemaReceiptStore.Receipt receipt() {
        return new DsSchemaReceiptStore.Receipt("upgrade", 5, 17, "MIGRATE_SCHEMA", "f".repeat(64), "", "", "3.4.3",
                "café-旧.tar.gz", "a".repeat(64), "IN_PROGRESS", true, false, 42L, 1735000000123L,
                Set.of(new DsSchemaMigration.ProcessIdentity(42L, 1735000000123L)), "");
    }

    @Test
    void historicalReceiptKeepsEncodingMissingFieldsAndOriginalProcessIdentity() throws Exception {
        Path path = receiptPath();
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

        assertThat(new DsSchemaReceiptStore(root).read("upgrade")).isEqualTo(receipt());
    }

    @Test
    void onlySchemaReceiptCanFallBackFromUnsupportedAtomicMove() throws Exception {
        Path path = receiptPath();
        var store = new DsSchemaReceiptStore(root);
        var receipt = receipt();
        for (var protocol : UpgradeStateFiles.values()) {
            Path target = protocol == UpgradeStateFiles.RECEIPT ? path : root.resolve(protocol.name() + ".properties");
            try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
                files.when(() -> Files.move(any(Path.class), eq(target), eq(ATOMIC_MOVE), eq(REPLACE_EXISTING)))
                        .thenThrow(new AtomicMoveNotSupportedException("temp", "target", "unsupported"));
                if (protocol == UpgradeStateFiles.RECEIPT) {
                    store.write(receipt);
                    files.verify(() -> Files.move(any(Path.class), eq(target), eq(REPLACE_EXISTING)));
                } else {
                    Files.writeString(target, "state=previous");
                    assertThatThrownBy(() -> protocol.store(target, receipt.toProperties())).isInstanceOf(AtomicMoveNotSupportedException.class);
                    assertThat(Files.readString(target)).isEqualTo("state=previous");
                }
            }
        }
        assertThat(store.read("upgrade")).isEqualTo(receipt);
        assertThat(Files.getPosixFilePermissions(path)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.getPosixFilePermissions(path.getParent())).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        Properties legacy = new Properties();
        try (var input = Files.newInputStream(path)) {
            legacy.load(input);
        }
        assertThat(legacy).isEqualTo(receipt.toProperties());
        try (var paths = Files.walk(root)) {
            assertThat(paths).noneMatch(file -> file.toString().endsWith(".tmp"));
        }
    }

    @Test
    void ordinaryMoveFailureKeepsPreviousReceiptAndCleansTemporaryFile() throws Exception {
        Path path = receiptPath();
        var store = new DsSchemaReceiptStore(root);
        var previous = receipt();
        store.write(previous);
        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            files.when(() -> Files.move(any(Path.class), eq(path), eq(ATOMIC_MOVE), eq(REPLACE_EXISTING)))
                    .thenThrow(new IOException("disk error"));
            assertThatThrownBy(() -> store.write(previous.withState("COMPLETED", true))).hasMessage("disk error");
        }
        assertThat(store.read("upgrade")).isEqualTo(previous);
        try (var paths = Files.list(path.getParent())) {
            assertThat(paths).containsExactly(path);
        }
    }
}
