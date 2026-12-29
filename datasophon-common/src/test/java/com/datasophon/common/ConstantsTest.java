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

package com.datasophon.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ConstantsTest {

    private static String previousLocation;

    @BeforeAll
    static void loadApiProperties() {
        previousLocation = System.setProperty("commonPropertiesLocation", Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
    }

    @AfterAll
    static void restoreProperties() {
        if (previousLocation == null) {
            System.clearProperty("commonPropertiesLocation");
        } else {
            System.setProperty("commonPropertiesLocation", previousLocation);
        }
    }

    @Test
    void explicitHomeTakesPrecedence() {
        assertEquals("/srv/init", Constants.resolveInitHome("  /srv/init  ", "/opt/master"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t\n"})
    void missingHomeFallsBackToMasterOrDefault(String missing) {
        assertEquals("/opt/master/datasophon-init", Constants.resolveInitHome(missing, "  /opt/master  "));
        assertEquals("/data/datasophon/datasophon-init", Constants.resolveInitHome(missing, missing));
    }

    @Test
    void workerArchiveUsesTheResolvedInitHome() {
        assertNotNull(Constants.MASTER_MANAGE_PACKAGE_PATH);
        assertFalse(Constants.MASTER_MANAGE_PACKAGE_PATH.startsWith("null/"), Constants.UNZIP_DDH_WORKER_CMD);
        assertNotNull(Constants.INIT_HOME);
        assertFalse(Constants.INIT_HOME.startsWith("null/"));
        assertEquals(Constants.INIT_HOME + "/packages", Constants.MASTER_MANAGE_PACKAGE_PATH);
        assertTrue(Constants.UNZIP_DDH_WORKER_CMD.startsWith("tar -zxf " + Constants.MASTER_MANAGE_PACKAGE_PATH + "/datasophon-worker.tar.gz "));
    }
}
