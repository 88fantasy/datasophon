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

package com.datasophon.worker.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.datasophon.common.utils.ExecResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

class InstallServiceHandlerCommandAndLinkTest {

    private static InstallServiceHandler newHandler() {
        InstallServiceHandler handler = new InstallServiceHandler();
        handler.setLogger(LoggerFactory.getLogger(InstallServiceHandlerCommandAndLinkTest.class));
        return handler;
    }

    @Test
    void runCommandDrainsLargeOutputWithoutDeadlock() {
        InstallServiceHandler handler = newHandler();

        ExecResult result = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> handler.runCommand(List.of("sh", "-c", "dd if=/dev/zero bs=1024 count=512 2>/dev/null | tr '\\0' 'x'"), 5L));

        assertThat(result.isSuccess()).isTrue();
    }

    @Test
    void runCommandSurfacesRealCommandErrorOutput() {
        InstallServiceHandler handler = newHandler();

        ExecResult result = handler.runCommand(List.of("sh", "-c", "echo 'tar: corrupted archive header' >&2; exit 2"), 5L);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getExecOut()).contains("exited 2").contains("tar: corrupted archive header");
    }

    @Test
    void doCreateLinkReplacesDanglingSymlinkAndRejectsRegularDirectory(@TempDir Path tempDir) throws Exception {
        InstallServiceHandler handler = newHandler();
        Path missingOldTarget = tempDir.resolve("ds-3.4.1-removed");
        Path newTarget = Files.createDirectories(tempDir.resolve("ds-3.4.3"));
        Path link = tempDir.resolve("ds");
        Files.createSymbolicLink(link, missingOldTarget);
        assertThat(Files.exists(link)).isFalse();
        assertThat(Files.isSymbolicLink(link)).isTrue();

        ExecResult replaced = handler.doCreateLink(link.toString(), newTarget.toString());

        assertThat(replaced.isSuccess()).isTrue();
        assertThat(Files.readSymbolicLink(link)).isEqualTo(newTarget);

        Path regularDir = Files.createDirectories(tempDir.resolve("real-dir"));
        ExecResult rejected = handler.doCreateLink(regularDir.toString(), newTarget.toString());
        assertThat(rejected.isSuccess()).isFalse();
        assertThat(rejected.getExecOut()).contains("not a link file");
    }

    @Test
    void checkIfPathOutOfBoxNormalizesTraversalSegments(@TempDir Path tempDir) {
        InstallServiceHandler handler = newHandler();
        Path base = tempDir.resolve("staging");
        String escaped = base + "/../../outside";

        assertThatThrownBy(() -> handler.checkIfPathOutOfBox(base.toString(), escaped))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("out of");
    }
}
