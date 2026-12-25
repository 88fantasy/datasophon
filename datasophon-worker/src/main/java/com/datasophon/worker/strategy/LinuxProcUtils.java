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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/** Linux process evidence. A missing process and an unreadable process are not interchangeable. */
final class LinuxProcUtils {

    static final Path DEFAULT_PROC_ROOT = Path.of("/proc");
    static final Pattern PID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final String DELETED_EXECUTABLE_SUFFIX = " (deleted)";
    private static final Pattern ZOMBIE = Pattern.compile("(?m)^State:\\s*Z(?:\\s|$)");
    private static final Pattern VM_SIZE = Pattern.compile("(?m)^VmSize:");
    private static final Pattern KERNEL_PARENT = Pattern.compile("(?m)^PPid:\\s*(?:0|2)\\s*$");

    private LinuxProcUtils() {
    }

    static Long parsePid(String value) {
        return value != null && PID.matcher(value).matches() ? number(value) : null;
    }

    private static Long number(String value) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException overflow) {
            return null;
        }
    }

    static List<Entry> processes(Path procRoot) throws IOException {
        try (var paths = Files.list(procRoot)) {
            return paths.map(path -> {
                Long pid = parsePid(path.getFileName().toString());
                return pid == null ? null : new Entry(pid, path);
            }).filter(Objects::nonNull).toList();
        }
    }

    static Optional<ProcessHandle> liveHandle(long pid) {
        return ProcessHandle.of(pid).filter(ProcessHandle::isAlive);
    }

    // Process receipts store epoch milliseconds, not the boot-relative clock ticks in stat.
    static Optional<Long> startEpochMillis(ProcessHandle process) {
        return process.info().startInstant().map(Instant::toEpochMilli);
    }

    static String directoryKey(Path directory) throws IOException {
        var attrs = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return attrs.isDirectory() && attrs.fileKey() != null ? attrs.fileKey().toString() : null;
    }

    record Executable(Path path, boolean deleted) {
    }

    static Executable executable(Path process) throws IOException {
        String raw = Files.readSymbolicLink(process.resolve("exe")).toString();
        boolean deleted = raw.endsWith(DELETED_EXECUTABLE_SUFFIX);
        return new Executable(Path.of(stripDeletedSuffix(raw)), deleted);
    }

    private static String stripDeletedSuffix(String value) {
        return value.endsWith(DELETED_EXECUTABLE_SUFFIX) ? value.substring(0, value.length() - DELETED_EXECUTABLE_SUFFIX.length()) : value;
    }

    static String[] nulFields(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8).split("\0", -1);
    }

    /** cmdline and environ are NUL-separated and may lack the final separator. */
    static List<String> readEntries(Path file) throws IOException {
        return Arrays.stream(nulFields(Files.readAllBytes(file))).filter(field -> !field.isEmpty()).toList();
    }

    static List<String> arguments(Path directory) throws IOException {
        return readEntries(directory.resolve("cmdline"));
    }

    static String executableName(Path directory) throws IOException {
        return stripDeletedSuffix(Files.readSymbolicLink(directory.resolve("exe")).getFileName().toString());
    }

    static Path workingDirectory(Path directory) throws IOException {
        return directory.resolve("cwd").toRealPath();
    }

    record Stat(Long parentPid, long groupId, Long startTimeTicks) {

        static Stat parse(String stat) throws IOException {
            // comm may itself contain spaces and ')'. The suffix starts at field 3 (state).
            int end = stat.lastIndexOf(')');
            String[] fields = stat.substring(end + 1).trim().split("\\s+");
            if (end < 0 || fields.length < 3) {
                throw new IOException("Linux process information is incomplete");
            }
            try {
                // Only PGID was mandatory for group scans, including short historical fixtures.
                return new Stat(number(fields[1]), Long.parseLong(fields[2]), fields.length > 19 ? number(fields[19]) : null);
            } catch (NumberFormatException e) {
                throw new IOException("Linux process group id is invalid", e);
            }
        }
    }

    record Entry(long pid, Path directory) {

        boolean alive() {
            return liveHandle(pid).isPresent();
        }

        Path linkedWorkingDirectory() throws IOException {
            return directory.resolve(Files.readSymbolicLink(directory.resolve("cwd"))).toRealPath();
        }

        boolean kernelOrZombie() throws IOException {
            String status = Files.readString(directory.resolve("status"));
            return ZOMBIE.matcher(status).find() || (!VM_SIZE.matcher(status).find() && KERNEL_PARENT.matcher(status).find());
        }

        boolean foreignProcess() {
            Path self = directory.resolveSibling("self");
            try {
                if (Files.exists(self)) {
                    var owner = Files.getOwner(directory);
                    var worker = Files.getOwner(self);
                    return owner != null && worker != null && !owner.equals(worker);
                }
            } catch (IOException ignored) {
                // No positive evidence of a foreign owner.
            }
            return false;
        }

        boolean inGroup(long processGroupId) throws IOException {
            try {
                return Stat.parse(Files.readString(directory.resolve("stat"))).groupId() == processGroupId;
            } catch (NoSuchFileException exited) {
                return false;
            } catch (AccessDeniedException denied) {
                // Unlike role verification, group scans skip inaccessible stat when self is absent.
                Path self = directory.resolveSibling("self");
                try {
                    if (Files.exists(self) && Files.getOwner(directory).equals(Files.getOwner(self))) {
                        throw denied;
                    }
                } catch (NoSuchFileException exited) {
                    // The process exited between the stat read and the owner lookup.
                }
                return false;
            }
        }
    }
}
