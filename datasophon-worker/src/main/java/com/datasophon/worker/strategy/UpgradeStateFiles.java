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

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Properties;
import java.util.UUID;

/** Each on-disk protocol retains its original encoding, sync requirements and move policy. */
enum UpgradeStateFiles {
    NODE("Datasophon service node deployment state", false),
    JOURNAL("Recovery command scope", false),
    RECEIPT("DolphinScheduler schema operation receipt; contains no credentials", true);

    private final String comment;
    private final boolean allowNonAtomicFallback;

    UpgradeStateFiles(String comment, boolean allowNonAtomicFallback) {
        this.comment = comment;
        this.allowNonAtomicFallback = allowNonAtomicFallback;
    }

    static Properties identity(String upgradeId, int clusterId, int serviceInstanceId) {
        Properties properties = new Properties();
        properties.setProperty("upgradeId", upgradeId);
        properties.setProperty("clusterId", Integer.toString(clusterId));
        properties.setProperty("serviceInstanceId", Integer.toString(serviceInstanceId));
        return properties;
    }

    static String orEmpty(Properties properties, String key) {
        return properties.getProperty(key, "");
    }

    static int integer(Properties properties, String key) {
        return Integer.parseInt(properties.getProperty(key));
    }

    static Properties load(Path path, LinkOption... options) throws IOException {
        Properties properties = new Properties();
        try (var input = Files.newInputStream(path, options)) {
            // Preserve Latin-1 and Unicode escapes. The UTF-8 grant fields are constrained to ASCII.
            properties.load(input);
        }
        return properties;
    }

    void createDirectories(Path path) throws IOException {
        Files.createDirectories(path);
        if (this == JOURNAL) {
            forceDirectory(path.getParent());
            if (Files.isSymbolicLink(path)) {
                throw new IOException("DS command journal cannot be a symlink");
            }
        } else if (this == RECEIPT) {
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
            } catch (UnsupportedOperationException ignored) {
                // The receipt temp file still requires owner-only permissions.
            }
        }
    }

    void forceDirectory(Path path) throws IOException {
        try (var directory = FileChannel.open(path, StandardOpenOption.READ)) {
            directory.force(true);
        } catch (UnsupportedOperationException unsupported) {
            if (this == JOURNAL) {
                throw unsupported;
            }
        }
    }

    void store(Path target, Properties properties) throws IOException {
        if (this == JOURNAL) {
            StringWriter writer = new StringWriter();
            properties.store(writer, comment);
            replace(target, writer.toString());
        } else {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            properties.store(bytes, comment);
            replace(target, ByteBuffer.wrap(bytes.toByteArray()));
        }
    }

    void replace(Path target, String value) throws IOException {
        replace(target, StandardCharsets.UTF_8.encode(value));
    }

    private void replace(Path target, ByteBuffer bytes) throws IOException {
        Path directory = target.getParent();
        Path temp = this == JOURNAL ? directory.resolve("recovery-" + UUID.randomUUID() + ".tmp")
                : Files.createTempFile(directory, this == RECEIPT ? ".receipt-" : target.getFileName().toString(), ".tmp");
        try {
            if (this == RECEIPT) {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            }
            if (this == JOURNAL) {
                writeNew(temp, bytes);
            } else {
                writeAndSync(temp, bytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                if (!allowNonAtomicFallback) {
                    throw unsupported;
                }
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            forceDirectory(directory);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    void writeNew(Path path, String value) throws IOException {
        writeNew(path, StandardCharsets.UTF_8.encode(value));
    }

    private void writeNew(Path path, ByteBuffer bytes) throws IOException {
        writeAndSync(path, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        forceDirectory(path.getParent());
    }

    private void writeAndSync(Path path, ByteBuffer bytes, OpenOption... options) throws IOException {
        try (var channel = FileChannel.open(path, options)) {
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            try {
                channel.force(true);
            } catch (UnsupportedOperationException unsupported) {
                if (this != RECEIPT) {
                    throw unsupported;
                }
            }
        }
    }

    /** Owns the descriptor even on contention, allowing close failures to be suppressed on the caller's rejection. */
    record LockAttempt(FileChannel channel, FileLock lock) implements Closeable {
    boolean acquired() {
        return lock != null;
    }

    @Override
    public void close() throws IOException {
        try (channel; lock) {
            // Release the lock before closing its descriptor.
        }
    }
    }

    static LockAttempt tryLock(FileChannel channel, boolean shared) throws IOException {
        try {
            return new LockAttempt(channel, channel.tryLock(0, Long.MAX_VALUE, shared));
        } catch (OverlappingFileLockException busy) {
            return new LockAttempt(channel, null);
        } catch (IOException | RuntimeException | Error failure) {
            try (channel) {
                throw failure;
            }
        }
    }
}
