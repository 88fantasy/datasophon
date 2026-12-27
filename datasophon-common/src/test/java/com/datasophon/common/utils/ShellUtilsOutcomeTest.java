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

package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

class ShellUtilsOutcomeTest {

    @Test
    void nonZeroExitKeepsOutputWithoutTimeoutSuffix() {
        ExecResult result = ShellUtils.exec(null, List.of("sh", "-c", "printf same; exit 3"), 5);

        assertFalse(result.isSuccess());
        assertEquals("same", result.getExecOut());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3, 4, 127})
    void returnsTheActualExitCodeWithIdenticalOutput(int code) {
        var outcome = ShellUtils.execWithOutcome(null, List.of("sh", "-c", "printf same >&2; exit " + code), 5);
        assertEquals(ShellUtils.ProcessStatus.EXITED, outcome.status());
        assertEquals(code, outcome.exitCode());
        assertEquals(code == 0, outcome.result().isSuccess());
        assertEquals("same", outcome.result().getExecOut());
    }

    @Test
    void startFailureHasNoExitCode() {
        var outcome = ShellUtils.execWithOutcome(null, List.of("/no-such-directory/ao02/missing"), 5);
        assertEquals(ShellUtils.ProcessStatus.START_FAILED, outcome.status());
        assertNull(outcome.exitCode());
        assertFalse(outcome.result().isSuccess());
        assertTrue(outcome.result().getExecErrOut().contains("IOException"));
        assertThrows(IllegalArgumentException.class, () -> ShellUtils.exec(null, List.of(), 1));
    }

    @Test
    void timeoutHasNoExitCodeEvenWhenProcessIsKilled() {
        var outcome = ShellUtils.execWithOutcome(null, List.of("sleep", "10"), 1);
        assertEquals(ShellUtils.ProcessStatus.TIMED_OUT, outcome.status());
        assertNull(outcome.exitCode());
        assertFalse(outcome.result().isSuccess());
        assertTrue(outcome.result().getExecOut().contains("Command timed out after 1 seconds"));
    }

    @Test
    void stdinAndLegacyShellResultsStayCompatible() {
        ExecResult stdin = ShellUtils.execWithStdin(null, List.of("cat"), "input", 0);
        assertTrue(stdin.isSuccess());
        assertEquals("input", stdin.getExecOut());
        assertEquals("active", ShellUtils.execShell("echo active").getExecOut());
        var shell = ShellUtils.execShellWithOutcome("exit 3");
        assertEquals(3, shell.exitCode());
        assertFalse(shell.result().isSuccess());
        assertEquals("call shell failed. error code is :3", shell.result().getExecOut());
        var execution = ShellUtils.executeWithExitCode(".", List.of("sh", "-c", "exit 3"), 5, LoggerFactory.getLogger(getClass()));
        assertEquals(3, execution.exitCode());
        assertFalse(execution.timedOut());
        assertEquals("script execute failed", execution.result().getExecOut());
    }
}
