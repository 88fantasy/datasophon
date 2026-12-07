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

import com.datasophon.common.Constants;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.DownloadResult;
import com.datasophon.common.utils.Sha256Utils;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;

final class DsSchemaPackage {

    private static final String WORKER_LIB_DIRECTORY = "datasophon-worker/lib";

    private static final String MYSQL_CONNECTOR_PREFIX = "mysql-connector-j-";

    private static final String JAR_SUFFIX = ".jar";

    private DsSchemaPackage() {
    }

    static StagedPackage stage(String packageName, String expectedSha256, String installDirName,
                               String expectedVersion, String upgradeId, Logger logger) throws Exception {
        if (!isFileName(packageName) || !isInstallDirName(installDirName) || !isSha256(expectedSha256)) {
            throw new IOException("DolphinScheduler target package fields are invalid");
        }
        DownloadResult download = StorageUtils.getPackageStorage().downloadPackageToLocal(packageName);
        failIfInterrupted();
        if (download == null || download.getTarget() == null) {
            throw new IOException("DolphinScheduler target package download returned no file");
        }
        Path packagePath = Path.of(download.getTarget()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(packagePath)) {
            throw new IOException("DolphinScheduler target package SHA-256 does not match");
        }
        failIfInterrupted();

        Path installRoot = Path.of(Constants.INSTALL_PATH).toAbsolutePath().normalize();
        Path hashRoot = Files.createTempDirectory(installRoot, ".ds-schema-hash-" + idToken(upgradeId) + "-");
        Path hashedPackage;
        try {
            hashedPackage = isolatePackage(packagePath, hashRoot);
            if (!Sha256Utils.constantTimeEquals(expectedSha256, sha256(hashedPackage))) {
                throw new IOException("DolphinScheduler target package SHA-256 does not match");
            }
        } catch (Exception e) {
            deleteTree(hashRoot);
            throw e;
        }
        failIfInterrupted();

        Path tempRoot = Files.createTempDirectory(installRoot, ".ds-schema-upgrade-" + idToken(upgradeId) + "-");
        boolean success = false;
        try {
            Files.setPosixFilePermissions(tempRoot,
                    EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE));
            extractRequiredFiles(hashedPackage, tempRoot, installDirName);
            Path packageRoot = tempRoot.resolve(installDirName).normalize();
            Path softVersion = packageRoot.resolve("tools/sql/sql/soft_version");
            Path script = packageRoot.resolve("tools/bin/upgrade-schema.sh");
            if (!Files.isRegularFile(softVersion) || !Files.isRegularFile(script)
                    || !expectedVersion.equals(Files.readString(softVersion).trim())) {
                throw new IOException("DolphinScheduler target package version or upgrade script is invalid");
            }
            Path workerConnector = findWorkerMysqlConnector(installRoot);
            Path toolsLibs = packageRoot.resolve("tools/libs");
            Files.createDirectories(toolsLibs);
            Path stagedConnector = toolsLibs.resolve("datasophon-worker-" + workerConnector.getFileName());
            Files.copy(workerConnector, stagedConnector, StandardCopyOption.COPY_ATTRIBUTES);
            failIfInterrupted();
            logger.info("Verified and staged DolphinScheduler package, official schema script, and Connector/J");
            success = true;
            return new StagedPackage(tempRoot, packageRoot, script, expectedVersion);
        } finally {
            deleteTree(hashRoot);
            if (!success) {
                deleteTree(tempRoot);
            }
        }
    }

    private static Path isolatePackage(Path source, Path directory) throws IOException {
        Path isolated = directory.resolve(source.getFileName()).normalize();
        if (!isolated.startsWith(directory)) {
            throw new IOException("DolphinScheduler package isolation path escapes its directory");
        }
        try {
            Files.createLink(isolated, source);
        } catch (UnsupportedOperationException | IOException e) {
            Files.copy(source, isolated);
        }
        return isolated;
    }

    private static void extractRequiredFiles(Path archive, Path stagingRoot, String expectedRoot) throws IOException {
        Map<String, ArchiveMember> members = inspectMembers(archive, expectedRoot);
        Set<String> selected = selectedMembers(members, expectedRoot);
        List<ArchiveMember> symbolicLinks = new ArrayList<>();

        try (TarArchiveInputStream tar = openTar(archive)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextTarEntry()) != null) {
                failIfInterrupted();
                String name = normalizeMemberName(entry.getName(), expectedRoot);
                if (!selected.contains(name)) {
                    transferEntry(tar, OutputStream.nullOutputStream());
                    continue;
                }
                ArchiveMember member = members.get(name);
                Path destination = stagingRoot.resolve(name).normalize();
                if (!destination.startsWith(stagingRoot)) {
                    throw new IOException("DolphinScheduler archive member escapes staging directory");
                }
                if (member.type() == MemberType.DIRECTORY) {
                    Files.createDirectories(destination);
                } else if (member.type() == MemberType.FILE) {
                    Files.createDirectories(destination.getParent());
                    try (OutputStream out = Files.newOutputStream(destination)) {
                        long copied = transferEntry(tar, out);
                        if (copied != entry.getSize()) {
                            throw new IOException("DolphinScheduler archive member was truncated");
                        }
                    }
                } else {
                    transferEntry(tar, OutputStream.nullOutputStream());
                    symbolicLinks.add(member);
                }
            }
        }

        for (ArchiveMember link : symbolicLinks) {
            failIfInterrupted();
            Path destination = stagingRoot.resolve(link.name()).normalize();
            Path linkTarget = Path.of(link.linkName());
            Files.createDirectories(destination.getParent());
            Files.createSymbolicLink(destination, linkTarget);
        }
    }

    private static Map<String, ArchiveMember> inspectMembers(Path archive, String expectedRoot) throws IOException {
        Map<String, ArchiveMember> members = new HashMap<>();
        try (TarArchiveInputStream tar = openTar(archive)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextTarEntry()) != null) {
                failIfInterrupted();
                String name = normalizeMemberName(entry.getName(), expectedRoot);
                MemberType type;
                if (entry.isSymbolicLink()) {
                    type = MemberType.SYMBOLIC_LINK;
                } else if (entry.isLink()) {
                    throw new IOException("DolphinScheduler archive contains a hard link");
                } else if (entry.isDirectory()) {
                    type = MemberType.DIRECTORY;
                } else if (entry.isFile()) {
                    type = MemberType.FILE;
                } else {
                    throw new IOException("DolphinScheduler archive contains an unsupported member type");
                }
                ArchiveMember member = new ArchiveMember(name, type, entry.getLinkName());
                if (members.putIfAbsent(name, member) != null) {
                    throw new IOException("DolphinScheduler archive contains a duplicate member");
                }
                if (type == MemberType.SYMBOLIC_LINK) {
                    normalizedLinkTarget(member, expectedRoot);
                }
            }
        }

        for (ArchiveMember member : members.values()) {
            failIfInterrupted();
            for (String parent = parentName(member.name()); parent != null; parent = parentName(parent)) {
                ArchiveMember parentMember = members.get(parent);
                if (parentMember != null && parentMember.type() != MemberType.DIRECTORY) {
                    throw new IOException("DolphinScheduler archive member has a non-directory parent");
                }
            }
            if (member.type() == MemberType.SYMBOLIC_LINK) {
                String target = resolveLink(member.name(), members, expectedRoot);
                if (!members.containsKey(target) && members.keySet().stream().noneMatch(name -> name.startsWith(target + "/"))) {
                    throw new IOException("DolphinScheduler archive contains a dangling symbolic link");
                }
            }
        }
        return members;
    }

    private static Set<String> selectedMembers(Map<String, ArchiveMember> members, String root) throws IOException {
        Set<String> selected = new HashSet<>();
        for (String name : members.keySet()) {
            if (isRequiredPath(name, root)) {
                selected.add(name);
            }
        }
        boolean changed;
        do {
            failIfInterrupted();
            changed = false;
            for (String name : List.copyOf(selected)) {
                ArchiveMember member = members.get(name);
                if (member != null && member.type() == MemberType.SYMBOLIC_LINK) {
                    String target = resolveLink(name, members, root);
                    if (members.containsKey(target) && selected.add(target)) {
                        changed = true;
                    }
                    for (String candidate : members.keySet()) {
                        if (candidate.startsWith(target + "/") && selected.add(candidate)) {
                            changed = true;
                        }
                    }
                }
            }
        } while (changed);
        if (!selected.contains(root + "/tools/bin/upgrade-schema.sh")
                || !selected.contains(root + "/tools/sql/sql/soft_version")) {
            throw new IOException("DolphinScheduler archive is missing required schema migration files");
        }
        return selected;
    }

    private static boolean isRequiredPath(String name, String root) {
        return name.equals(root)
                || name.startsWith(root + "/tools/conf/")
                || name.equals(root + "/tools/conf")
                || name.startsWith(root + "/tools/sql/")
                || name.equals(root + "/tools/sql")
                || name.startsWith(root + "/tools/libs/")
                || name.equals(root + "/tools/libs")
                || name.equals(root + "/tools/bin/upgrade-schema.sh")
                || name.startsWith(root + "/libs/")
                || name.equals(root + "/libs");
    }

    private static String normalizeMemberName(String name, String expectedRoot) throws IOException {
        if (name == null || name.isBlank() || name.indexOf('\\') >= 0 || name.startsWith("/")) {
            throw new IOException("DolphinScheduler archive contains an invalid member path");
        }
        String withoutTrailingSlash = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        for (String segment : withoutTrailingSlash.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IOException("DolphinScheduler archive contains a traversal path");
            }
        }
        Path normalized = Path.of(withoutTrailingSlash).normalize();
        if (normalized.isAbsolute() || !normalized.toString().equals(withoutTrailingSlash)
                || !(withoutTrailingSlash.equals(expectedRoot) || withoutTrailingSlash.startsWith(expectedRoot + "/"))) {
            throw new IOException("DolphinScheduler archive has an unexpected top-level directory");
        }
        return withoutTrailingSlash;
    }

    private static String normalizedLinkTarget(ArchiveMember member, String expectedRoot) throws IOException {
        String linkName = member.linkName();
        if (linkName == null || linkName.isBlank() || linkName.indexOf('\\') >= 0 || linkName.startsWith("/")) {
            throw new IOException("DolphinScheduler archive contains an invalid symbolic link");
        }
        Path linkPath = Path.of(member.name()).getParent().resolve(linkName).normalize();
        String target = linkPath.toString();
        if (linkPath.isAbsolute() || !(target.equals(expectedRoot) || target.startsWith(expectedRoot + "/"))) {
            throw new IOException("DolphinScheduler archive symbolic link escapes its root");
        }
        return target;
    }

    private static String resolveLink(String name, Map<String, ArchiveMember> members, String expectedRoot) throws IOException {
        String current = name;
        Set<String> visited = new HashSet<>();
        for (int depth = 0; depth < 64; depth++) {
            String[] segments = current.split("/");
            boolean changed = false;
            StringBuilder prefix = new StringBuilder();
            for (int index = 0; index < segments.length; index++) {
                if (index > 0) {
                    prefix.append('/');
                }
                prefix.append(segments[index]);
                ArchiveMember member = members.get(prefix.toString());
                if (member != null && member.type() == MemberType.SYMBOLIC_LINK) {
                    if (!visited.add(prefix.toString())) {
                        throw new IOException("DolphinScheduler archive contains a symbolic link cycle");
                    }
                    String target = normalizedLinkTarget(member, expectedRoot);
                    String suffix = index + 1 == segments.length ? ""
                            : "/" + String.join("/",
                                    java.util.Arrays.copyOfRange(segments, index + 1, segments.length));
                    current = Path.of(target + suffix).normalize().toString();
                    if (!(current.equals(expectedRoot) || current.startsWith(expectedRoot + "/"))) {
                        throw new IOException("DolphinScheduler archive symbolic link escapes its root");
                    }
                    changed = true;
                    break;
                }
            }
            if (!changed) {
                return current;
            }
        }
        throw new IOException("DolphinScheduler archive symbolic link chain is ambiguous");
    }

    private static String parentName(String name) {
        int slash = name.lastIndexOf('/');
        return slash < 0 ? null : name.substring(0, slash);
    }

    private static TarArchiveInputStream openTar(Path archive) throws IOException {
        return new TarArchiveInputStream(new GzipCompressorInputStream(
                new BufferedInputStream(Files.newInputStream(archive))));
    }

    private static long transferEntry(TarArchiveInputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long copied = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            failIfInterrupted();
            output.write(buffer, 0, count);
            copied += count;
        }
        return copied;
    }

    static Path findWorkerMysqlConnector(Path installRoot) throws IOException {
        Path libDir = installRoot.resolve(WORKER_LIB_DIRECTORY).normalize();
        if (!libDir.startsWith(installRoot) || !Files.isDirectory(libDir)) {
            throw new IOException("Worker MySQL Connector/J is unavailable");
        }
        List<Path> matches;
        try (var entries = Files.list(libDir)) {
            matches = entries
                    .filter(Files::isRegularFile)
                    .filter(path -> {
                        String fileName = path.getFileName().toString();
                        return fileName.startsWith(MYSQL_CONNECTOR_PREFIX) && fileName.endsWith(JAR_SUFFIX);
                    })
                    .sorted()
                    .toList();
        }
        if (matches.size() != 1) {
            throw new IOException(matches.isEmpty()
                    ? "Worker MySQL Connector/J is unavailable"
                    : "Multiple Worker MySQL Connector/J jars found: " + matches.size());
        }
        return matches.get(0);
    }

    private static void failIfInterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("DolphinScheduler package staging was interrupted");
        }
    }

    private static String sha256(Path file) throws IOException {
        failIfInterrupted();
        String hex = Sha256Utils.sha256Hex(file);
        failIfInterrupted();
        return hex;
    }

    static boolean isFileName(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,255}")
                && !".".equals(value) && !"..".equals(value);
    }

    static boolean isInstallDirName(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
                && !".".equals(value) && !"..".equals(value);
    }

    private static boolean isSha256(String value) {
        return Sha256Utils.isValidHex(value);
    }

    private static String idToken(String upgradeId) {
        if (upgradeId == null || upgradeId.isBlank()) {
            return "unknown";
        }
        return Integer.toHexString(upgradeId.hashCode());
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(root)) {
            Files.deleteIfExists(root);
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(file)) {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) {
                    throw error;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private enum MemberType {
        DIRECTORY,
        FILE,
        SYMBOLIC_LINK
    }

    private record ArchiveMember(String name, MemberType type, String linkName) {
    }

    static final class StagedPackage implements AutoCloseable {

        private final Path stagingRoot;

        private final Path packageRoot;

        private final Path upgradeScript;

        private final String version;

        StagedPackage(Path stagingRoot, Path packageRoot, Path upgradeScript, String version) {
            this.stagingRoot = stagingRoot;
            this.packageRoot = packageRoot;
            this.upgradeScript = upgradeScript;
            this.version = version;
        }

        Path packageRoot() {
            return packageRoot;
        }

        Path upgradeScript() {
            return upgradeScript;
        }

        String version() {
            return version;
        }

        @Override
        public void close() throws IOException {
            deleteTree(stagingRoot);
        }
    }
}
