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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LinuxProcUtilsTest {

    @Test
    void injectedProcHonorsPidBoundsAndPreservesEpochMillisWhenReadingTheGroup(@TempDir Path proc) throws Exception {
        for (String name : List.of("self", "0", "01", "-1", "9223372036854775808")) {
            Files.writeString(Files.createDirectory(proc.resolve(name)).resolve("stat"), "invalid");
        }
        var current = ProcessHandle.current();
        var directory = Files.createDirectory(proc.resolve(Long.toString(current.pid())));
        String stat = current.pid() + " (command ) with spaces) S 2 87 " + "0 ".repeat(16) + "1234";
        Files.writeString(directory.resolve("stat"), stat);
        assertThat(LinuxProcUtils.Stat.parse(stat)).isEqualTo(new LinuxProcUtils.Stat(2L, 87L, 1234L));
        assertThat(DsProcessTreeRunner.processGroupMembers(proc, 87)).containsExactly(
                new DsSchemaMigration.ProcessIdentity(current.pid(), current.info().startInstant().orElseThrow().toEpochMilli()));
        assertThat(DsProcessTreeRunner.processGroupMembers(proc, 88)).isEmpty();
        Files.delete(directory.resolve("stat"));
        assertThat(DsProcessTreeRunner.processGroupMembers(proc, 87)).isEmpty();
    }

    @Test
    void shortStatRequiresAValidGroupAndDeniedSameOwnerStatBlocksObservation(@TempDir Path proc) throws Exception {
        Files.createDirectory(proc.resolve("self"));
        Path file = Files.writeString(Files.createDirectory(proc.resolve("42")).resolve("stat"), "42 (cmd) S 1 99");
        var entry = LinuxProcUtils.processes(proc).getFirst();
        assertThat(entry.inGroup(99)).isTrue();
        Files.writeString(file, "42 (cmd) S 1 bad");
        assertThatThrownBy(() -> entry.inGroup(99)).isInstanceOf(IOException.class).hasMessageContaining("group id");
        Files.writeString(file, "42 (cmd) S 1");
        assertThatThrownBy(() -> entry.inGroup(99)).isInstanceOf(IOException.class).hasMessageContaining("incomplete");
        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            files.when(() -> Files.readString(file)).thenThrow(new AccessDeniedException(file.toString()));
            assertThatThrownBy(() -> entry.inGroup(99)).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test
    void nulSeparatedProcEntriesAndShellValuesUseDifferentEmptyFieldRules(@TempDir Path proc) throws Exception {
        Files.writeString(proc.resolve("cmdline"), "java\0\0角色");
        assertThat(LinuxProcUtils.arguments(proc)).containsExactly("java", "角色");
        Files.writeString(proc.resolve("environ"), "NAME=value=a\0EMPTY=\0");
        assertThat(LinuxProcUtils.readEntries(proc.resolve("environ"))).containsExactly("NAME=value=a", "EMPTY=");
        assertThat(LinuxProcUtils.nulFields("url\0user\0\0home\0".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .containsExactly("url", "user", "", "home", "");
    }

    @Test
    void pidSymlinksAreNeitherReadableNorAbsent(@TempDir Path root) throws Exception {
        Path actual = Files.writeString(root.resolve("actual"), " 42\n");
        Path pid = Files.createSymbolicLink(root.resolve("pid"), actual);
        assertThat(AbstractRoleStopVerifier.readPidFile(actual)).isEqualTo("42");
        assertThat(AbstractRoleStopVerifier.readPidFile(pid)).isNull();
        Files.delete(actual);
        assertThat(AbstractRoleStopVerifier.pidFileIsAbsent(pid)).isFalse();
    }
}
