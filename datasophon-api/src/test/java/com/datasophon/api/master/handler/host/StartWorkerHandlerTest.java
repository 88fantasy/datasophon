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

package com.datasophon.api.master.handler.host;

import static org.assertj.core.api.Assertions.assertThat;

import com.datasophon.common.model.HostInfo;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Properties;

import org.junit.jupiter.api.Test;

class StartWorkerHandlerTest {

    @Test
    void workerOverridesUseIpsAndReplaceLoopbackAddresses() {
        HostInfo host = new HostInfo();
        host.setHostname("ddh-02");
        host.setIp("192.168.10.132");

        String nexusCredentialFixture = String.join("-", "fixture", "nexus", "$\\#=");
        String mysqlCredentialFixture = String.join("-", "fixture", "mysql", "!#=");

        Map<String, String> overrides = StartWorkerHandler.buildWorkerOverrides(
                host, 7, "192.168.10.131", "8080", true,
                "127.0.0.1", 8081, "nexus-user", nexusCredentialFixture,
                "localhost", "3306", "datasophon", "root", mysqlCredentialFixture);

        assertThat(overrides)
                .containsEntry("masterHost", "192.168.10.131")
                .containsEntry("server.port", "8080")
                .containsEntry("clusterId", "7")
                .containsEntry("worker.hostname", "ddh-02")
                .containsEntry("worker.ip", "192.168.10.132")
                .containsEntry("nexus.ip", "192.168.10.131")
                .containsEntry("nexus.password", nexusCredentialFixture)
                .containsEntry("mysql.ip", "192.168.10.131")
                .containsEntry("mysql.port", "3306")
                .containsEntry("mysql.database", "datasophon")
                .containsEntry("mysql.username", "root")
                .containsEntry("mysql.password", mysqlCredentialFixture);
    }

    @Test
    void mergeWorkerPropertiesPreservesBaseSettingsDeduplicatesAndRoundTripsSpecialChars() throws IOException {
        HostInfo host = new HostInfo();
        host.setHostname("ddh-02");
        host.setIp("192.168.10.132");

        String base = """
                install.path=/data/install_datasophon
                clusterId=17
                rows=200
                # mysql config
                mysql.ip=127.0.0.1
                mysql.port=3306
                mysql.database=datasophon
                mysql.username=root
                mysql.password=
                nexus.ip=127.0.0.1
                nexus.password=
                masterHost=app1
                masterHost=stale-duplicate
                # worker.hostname=
                server.port=8080
                temp.dir=/tmp/datasophon
                """;

        String nexusCredentialFixture = String.join("", "fixture", "$nx", "\\=#1");
        String mysqlCredentialFixture = String.join("", "fixture", "$my", "\\=#2");

        Map<String, String> overrides = StartWorkerHandler.buildWorkerOverrides(
                host, 7, "192.168.10.131", "8080", true,
                "192.168.10.199", 8081, "admin", nexusCredentialFixture,
                "192.168.10.131", "3306", "datasophon", "root", mysqlCredentialFixture);

        String merged = StartWorkerHandler.mergeWorkerProperties(base, overrides);

        assertThat(merged).contains("# mysql config");
        assertThat(merged).contains("# worker.hostname=");
        assertThat(merged.lines().filter(line -> line.startsWith("masterHost=")).count()).isEqualTo(1);

        Properties loaded = new Properties();
        loaded.load(new ByteArrayInputStream(merged.getBytes(StandardCharsets.UTF_8)));
        assertThat(loaded)
                .containsEntry("install.path", "/data/install_datasophon")
                .containsEntry("rows", "200")
                .containsEntry("temp.dir", "/tmp/datasophon")
                .containsEntry("clusterId", "7")
                .containsEntry("masterHost", "192.168.10.131")
                .containsEntry("worker.hostname", "ddh-02")
                .containsEntry("worker.ip", "192.168.10.132")
                .containsEntry("nexus.ip", "192.168.10.199")
                .containsEntry("nexus.password", nexusCredentialFixture)
                .containsEntry("mysql.ip", "192.168.10.131")
                .containsEntry("mysql.password", mysqlCredentialFixture);
    }
}
