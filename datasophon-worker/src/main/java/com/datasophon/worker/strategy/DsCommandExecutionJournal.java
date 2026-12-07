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

import com.datasophon.common.model.DsCommandIdentity;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import cn.hutool.crypto.SecureUtil;

/** Durable revocation of RPC chains; it does not prove that daemon or migration processes have stopped. */
public final class DsCommandExecutionJournal {
    public static final class RejectedException extends IOException {
        public RejectedException(String message) {
            super(message);
        }
    }

    private static final ConcurrentHashMap<Path, ReentrantLock> CONTROL_LOCKS = new ConcurrentHashMap<>();

    private final Path root;

    public DsCommandExecutionJournal(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /** Register support durably before the Manager dispatches any mutation for this command. */
    public void open(DsCommandIdentity identity) throws Exception {
        Path directory = directory(identity);
        withControlLock(directory, () -> {
            bind(directory, identity);
            rejectRevoked(directory);
            if (Files.exists(directory.resolve("active"), LinkOption.NOFOLLOW_LINKS)) {
                throw new RejectedException("DS command has prior active execution evidence");
            }
            Path enrolled = directory.resolve("enrolled");
            if (!Files.exists(enrolled, LinkOption.NOFOLLOW_LINKS)) {
                writeNew(enrolled, binding(identity));
            }
            if (!enrolled(directory, identity)) {
                throw new RejectedException("Invalid DS command enrollment");
            }
            return null;
        });
    }

    public <T> T execute(DsCommandIdentity identity, Callable<T> action, Predicate<T> exitConfirmed) throws Exception {
        Path directory = directory(identity);
        try (FileChannel channel = lockChannel(directory.resolve("execution.lock")); FileLock lock = tryLock(channel)) {
            if (lock == null) {
                throw new IOException("DS command RPC chain is busy");
            }
            withControlLock(directory, () -> {
                bind(directory, identity);
                rejectRevoked(directory);
                if (!enrolled(directory, identity)) {
                    throw new RejectedException("DS command requires durable enrollment before execution");
                }
                if (Files.exists(directory.resolve("active"), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("DS command has uncertain prior execution evidence");
                }
                writeNew(directory.resolve("active"), binding(identity));
                return null;
            });
            T result = action.call();
            // Retain evidence when an external child may still be alive.
            if (exitConfirmed.test(result)) {
                withControlLock(directory, () -> {
                    bind(directory, identity);
                    Files.deleteIfExists(directory.resolve("active"));
                    forceDirectory(directory);
                    return null;
                });
            }
            return result;
        }
    }

    /** Revoke first, then test whether every admitted chain has a confirmed exit. */
    public boolean revokeAndVerify(DsCommandIdentity identity) throws Exception {
        Path directory = directory(identity);
        return withControlLock(directory, () -> {
            bind(directory, identity);
            Path revoked = directory.resolve("revoked");
            if (!Files.exists(revoked, LinkOption.NOFOLLOW_LINKS)) {
                writeNew(revoked, binding(identity));
            }
            if (Files.isSymbolicLink(revoked) || !Files.readString(revoked).equals(binding(identity))) {
                throw new IOException("Invalid DS command revocation identity");
            }
            try (FileChannel channel = lockChannel(directory.resolve("execution.lock")); FileLock lock = tryLock(channel)) {
                return enrolled(directory, identity) && lock != null
                        && !Files.exists(directory.resolve("active"), LinkOption.NOFOLLOW_LINKS);
            }
        });
    }

    private static void rejectRevoked(Path directory) throws RejectedException {
        if (Files.exists(directory.resolve("revoked"), LinkOption.NOFOLLOW_LINKS)) {
            throw new RejectedException("DS command has been revoked");
        }
    }

    private static boolean enrolled(Path directory, DsCommandIdentity identity) throws IOException {
        Path enrolled = directory.resolve("enrolled");
        return Files.isRegularFile(enrolled, LinkOption.NOFOLLOW_LINKS)
                && Files.readString(enrolled).equals(binding(identity));
    }

    private static String scope(DsCommandIdentity identity) {
        return identity.clusterId() + "\n" + identity.serviceInstanceId() + "\n" + identity.commandId();
    }

    private static String binding(DsCommandIdentity identity) {
        return scope(identity) + "\n" + identity.upgradeId();
    }

    private Path directory(DsCommandIdentity identity) throws IOException {
        Files.createDirectories(root);
        forceDirectory(root.getParent());
        if (Files.isSymbolicLink(root)) {
            throw new IOException("DS command journal cannot be a symlink");
        }
        Path directory = root.resolve(SecureUtil.sha256(scope(identity)));
        Files.createDirectories(directory);
        forceDirectory(root);
        if (Files.isSymbolicLink(directory)) {
            throw new IOException("DS command journal cannot be a symlink");
        }
        return directory;
    }

    private static void bind(Path directory, DsCommandIdentity identity) throws IOException {
        Path binding = directory.resolve("identity");
        if (!Files.exists(binding, LinkOption.NOFOLLOW_LINKS)) {
            writeNew(binding, binding(identity));
        }
        if (Files.isSymbolicLink(binding) || !Files.readString(binding).equals(binding(identity))) {
            throw new IOException("DS command identity mismatch or incomplete journal");
        }
    }

    private static <T> T withControlLock(Path directory, Callable<T> action) throws Exception {
        Path key = directory.toAbsolutePath().normalize();
        ReentrantLock mutex = CONTROL_LOCKS.computeIfAbsent(key, ignored -> new ReentrantLock());
        boolean locked;
        try {
            locked = mutex.tryLock(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
        if (!locked) {
            throw new IOException("DS command journal is busy; retry readback");
        }
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try (FileChannel channel = lockChannel(directory.resolve("control.lock")); FileLock lock = tryLock(channel)) {
                    if (lock != null) {
                        return action.call();
                    }
                }
                if (System.nanoTime() >= deadline) {
                    throw new IOException("DS command journal is busy; retry readback");
                }
                try {
                    Thread.sleep(10L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        } finally {
            mutex.unlock();
        }
    }

    private static FileChannel lockChannel(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    private static FileLock tryLock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException e) {
            return null;
        }
    }

    private static void writeNew(Path path, String value) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(value);
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
        forceDirectory(path.getParent());
    }

    private static void forceDirectory(Path path) throws IOException {
        try (FileChannel directory = FileChannel.open(path, StandardOpenOption.READ)) {
            directory.force(true);
        }
    }
}
