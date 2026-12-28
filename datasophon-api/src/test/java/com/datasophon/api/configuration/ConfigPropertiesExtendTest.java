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

package com.datasophon.api.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigPropertiesExtendTest {

    @Test
    void loadsOnlyApiPropertiesAndIgnoresLegacyLocalFile(@TempDir Path tempDir) throws Exception {
        Path confDir = Files.createDirectories(tempDir.resolve("conf"));
        Files.writeString(confDir.resolve("api.properties"), """
                mysql.ip=192.168.10.131
                mysql.database=from-api
                empty.key=
                """);
        Files.writeString(confDir.resolve("api.local.properties"), """
                mysql.database=from-legacy-local
                only.local=should-not-load
                """);

        Properties loaded = new ConfigPropertiesExtend().loadCustomProperties(tempDir);

        assertThat(loaded)
                .containsEntry("mysql.ip", "192.168.10.131")
                .containsEntry("mysql.database", "from-api")
                .doesNotContainKey("empty.key")
                .doesNotContainKey("only.local");
    }
}
