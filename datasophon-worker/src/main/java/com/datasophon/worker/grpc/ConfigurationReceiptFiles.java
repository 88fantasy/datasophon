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

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Files for ordinary command receipts, isolated by directory. A published lock inode is never renamed or pruned. */
final class ConfigurationReceiptFiles {

    private static final Set<Path> HELD = new HashSet<>();
    private static final Set<String> RESERVED = Set.of(".ds-command-executions", ".ds-schema-upgrades", ".datasophon-node-deployments");
    private static final int MAX_BYTES = 1024 * 1024;
    private final Path root;

    ConfigurationReceiptFiles(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    private static void checkPath(Path path) throws IOException {
        for (Path part : path) {
            if (RESERVED.contains(part.toString().toLowerCase(Locale.ROOT))) {
                throw new IOException("Reserved upgrade directory");
            }
        }
    }

    Path directory(boolean create) throws IOException {
        checkPath(root);
        if (root.getParent() == null || !Files.isDirectory(root.getParent())) {
            throw new IOException("Missing receipt storage parent");
        }
        if (create && Files.notExists(root, NOFOLLOW_LINKS)) {
            checkPath(root.getParent().toRealPath());
            try {
                Files.createDirectory(root, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (FileAlreadyExistsException concurrent) {
                // A concurrent first command may have created the directory.
            }
        }
        var attrs = Files.readAttributes(root, PosixFileAttributes.class, NOFOLLOW_LINKS);
        if (!attrs.isDirectory() || !attrs.permissions().equals(PosixFilePermissions.fromString("rwx------"))) {
            throw new IOException("Expected a private receipt directory");
        }
        Path directory = root.toRealPath();
        checkPath(directory);
        return directory;
    }

    static boolean present(Path file) throws IOException {
        try {
            var attrs = Files.readAttributes(file, PosixFileAttributes.class, NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || !attrs.permissions().equals(PosixFilePermissions.fromString("rw-------"))) {
                throw new IOException("Expected a private receipt file");
            }
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    static byte[] read(Path file) throws IOException {
        try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(MAX_BYTES + 1);
            if (data.length > MAX_BYTES) {
                throw new IOException("Oversized receipt");
            }
            return data;
        }
    }

    static void publish(Path file, byte[] data) throws IOException {
        if (data.length > MAX_BYTES) {
            throw new IOException("Oversized receipt");
        }
        Path dir = file.getParent();
        Path temp = Files.createTempFile(dir, ".receipt-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            try (var channel = FileChannel.open(temp, WRITE, NOFOLLOW_LINKS)) {
                var buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try {
                sync(dir);
            } catch (IOException failure) {
                // Do not expose an unconfirmed rename as a successful completion. The guard survives.
                Files.deleteIfExists(file);
                throw failure;
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static void sync(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, READ)) {
            channel.force(true);
        }
    }

    // Even closing a second descriptor for this inode can release the JVM's POSIX lock.
    // The caller always supplies a canonical directory and a canonical lower-case UUID.
    static synchronized Closeable acquire(Path path, boolean create) throws IOException {
        if (HELD.contains(path)) {
            return null;
        }
        FileChannel channel;
        try {
            channel = create ? FileChannel.open(path, Set.of(CREATE_NEW, WRITE, NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                    : FileChannel.open(path, WRITE, NOFOLLOW_LINKS);
        } catch (FileAlreadyExistsException duplicate) {
            return null;
        }
        try {
            // Only a transient read-only probe can hold a just-created inode.
            FileLock lock = create ? channel.lock() : channel.tryLock();
            if (lock == null) {
                channel.close();
                return null;
            }
            if (create) {
                // Another process may have just created the root and not yet synced its parent.
                sync(path.getParent().getParent());
                channel.force(true);
            }
            HELD.add(path);
            return () -> {
                try (channel; lock) {
                    // Close the lock and channel before another descriptor can be opened.
                } finally {
                    synchronized (ConfigurationReceiptFiles.class) {
                        HELD.remove(path);
                    }
                }
            };
        } catch (IOException | RuntimeException | Error failure) {
            channel.close();
            if (create) {
                Files.deleteIfExists(path);
            }
            throw failure;
        }
    }

    static synchronized boolean active(Path path) throws IOException {
        if (HELD.contains(path)) {
            return true;
        }
        try (
                var channel = FileChannel.open(path, READ, NOFOLLOW_LINKS);
                var probe = channel.tryLock(0, Long.MAX_VALUE, true)) {
            return probe == null;
        }
    }
}
