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
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Shared decoding of Linux process files; callers retain their own identity and stop rules. */
final class LinuxProcUtils {

    static final Pattern PID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final String DELETED_EXECUTABLE_SUFFIX = " (deleted)";

    private LinuxProcUtils() {
    }

    record Executable(Path path, boolean deleted) {
    }

    static Executable executable(Path executable) throws IOException {
        String raw = Files.readSymbolicLink(executable).toString();
        boolean deleted = raw.endsWith(DELETED_EXECUTABLE_SUFFIX);
        return new Executable(Path.of(deleted ? raw.substring(0, raw.length() - DELETED_EXECUTABLE_SUFFIX.length()) : raw), deleted);
    }

    static boolean foreignProcess(Path procRoot, Path processDirectory) {
        Path self = procRoot.resolve("self");
        try {
            if (!Files.exists(self)) {
                return false;
            }
            UserPrincipal processOwner = Files.getOwner(processDirectory);
            UserPrincipal selfOwner = Files.getOwner(self);
            return processOwner != null && selfOwner != null && !processOwner.equals(selfOwner);
        } catch (NoSuchFileException e) {
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    static String executableName(Path executable) throws IOException {
        // /proc/<pid>/exe still identifies the executable after its directory entry is deleted.
        String name = Files.readSymbolicLink(executable).getFileName().toString();
        return name.endsWith(DELETED_EXECUTABLE_SUFFIX)
                ? name.substring(0, name.length() - DELETED_EXECUTABLE_SUFFIX.length())
                : name;
    }

    static List<String> commandArguments(Path cmdline) throws IOException {
        byte[] bytes = Files.readAllBytes(cmdline);
        if (bytes.length == 0) {
            return List.of();
        }
        List<String> args = new ArrayList<>();
        int start = 0;
        for (int index = 0; index < bytes.length; index++) {
            if (bytes[index] == 0) {
                if (index > start) {
                    args.add(new String(bytes, start, index - start, StandardCharsets.UTF_8));
                }
                start = index + 1;
            }
        }
        if (start < bytes.length) {
            args.add(new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8));
        }
        return args;
    }

}
