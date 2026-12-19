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

import com.datasophon.common.model.ServiceRoleRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

import cn.hutool.crypto.SecureUtil;

/** Bind stop evidence to reviewed program bytes AND the exact role and invocation in the DDL. */
final class StatusProgram {

    private static final String END = "# DDH_STATUS_END\n";

    private StatusProgram() {
    }

    static boolean trusted(String service, String role, Path home, ServiceRoleRunner runner) {
        if (runner == null || runner.getProgram() == null || runner.getArgs() == null || service == null) {
            return false;
        }
        try {
            Path file = home.resolve(runner.getProgram());
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().startsWith(home.toRealPath())
                    || Files.size(file) > 1024 * 1024) {
                return false;
            }
            return matchesDigest(service, role, runner, digest(service, Files.readString(file)));
        } catch (IOException | SecurityException e) {
            return false;
        }
    }

    // Generated scripts exit on every status branch before END. Only normalize literal path arguments.
    private static String digest(String service, String script) {
        int end = script.indexOf(END);
        if (end < 0) {
            return SecureUtil.sha256(script);
        }
        String status = script.substring(0, end + END.length());
        if ("NGINX".equals(service)) {
            status = status.replaceFirst("(?m)^  base_dir='/[a-zA-Z0-9_./-]+/nginx-exporter'$", "  base_dir=''");
        } else if ("JUICEFS".equals(service)) {
            status = status.replaceFirst("(?m)^  }\\n(?:  check_mount '/[a-zA-Z0-9_./-]+'\\n)+(?=  case )", "  }\n");
        }
        return SecureUtil.sha256(status);
    }

    private static boolean matches(String service, String role, ServiceRoleRunner runner,
                                   String expectedService, String expectedRole, String program, String... args) {
        return expectedService.equals(service) && expectedRole.equals(role)
                && program.equals(runner.getProgram()) && List.of(args).equals(runner.getArgs());
    }

    private static boolean matchesDigest(String service, String role, ServiceRoleRunner runner, String digest) {
        return switch (digest) {
            case "ba5d7f15c0855b7b66c16fb490926a0965c6a440df85cf63803302cca213d19c" ->
                matches(service, role, runner, "APISIX", "Apisix", "control.sh", "status");
            case "122478210e1121d68004fd9d136c53a423e03e967c5aabdd8f2d81877638c991" ->
                matches(service, role, runner, "DORIS", "DorisFE", "fe/bin/status_fe.sh", "status", "fe");
            case "df8b9c1a88083c1c69fa86efc465aea365949fbbde79297766e244e41a380a7f" ->
                matches(service, role, runner, "DORIS", "DorisBE", "be/bin/status_be.sh", "status", "be");
            case "757ff0331830ecbb39109bb3b71c41b006ced77f89ae6bd54416b748b7d2351d" ->
                matches(service, role, runner, "ELASTICSEARCH", "ElasticSearch", "control_es.sh", "status", "elasticsearch");
            case "d0cce8dbdd951d9cb8698622d18cdc9eb91798d701c9522df68125a6e6af8928" ->
                matches(service, role, runner, "ELASTICSEARCH", "EsExporter", "elasticsearch-exporter/control_es_exporter.sh", "status", "es_exporter");
            case "4103a108cf07b18e553befe3e27c1caaffc46b97c8e48267fc4f0c7d7b747556" ->
                matches(service, role, runner, "FLINK", "FlinkHistory", "control_history.sh", "status");
            case "383ae8ca1a8d18815cb1edcd60d4b9dcd3a69e1a85cbae16c34f39d6e567fe82" ->
                matches(service, role, runner, "HDFS", "DataNode", "control_hadoop.sh", "status", "datanode")
                        || matches(service, role, runner, "HDFS", "HttpFs", "control_hadoop.sh", "status", "httpfs")
                        || matches(service, role, runner, "HDFS", "JournalNode", "control_hadoop.sh", "status", "journalnode")
                        || matches(service, role, runner, "HDFS", "NameNode", "control_hadoop.sh", "status", "namenode")
                        || matches(service, role, runner, "HDFS", "ZKFC", "control_hadoop.sh", "status", "zkfc")
                        || matches(service, role, runner, "YARN", "HistoryServer", "control_hadoop.sh", "status", "historyserver")
                        || matches(service, role, runner, "YARN", "NodeManager", "control_hadoop.sh", "status", "nodemanager")
                        || matches(service, role, runner, "YARN", "ResourceManager", "control_hadoop.sh", "status", "resourcemanager");
            case "b8fe35e713b0836af34c0998ed091596c6f510ba2f281768156fc45141fa9286" ->
                matches(service, role, runner, "HIVE", "HiveMetaStore", "control_hive.sh", "status", "hivemetastore")
                        || matches(service, role, runner, "HIVE", "HiveServer2", "control_hive.sh", "status", "hiveserver2");
            case "692a20ddeab517089e17b9d17044ff3bbd52e5a787fa0e861b65edcdd95d85c5" ->
                matches(service, role, runner, "JUICEFS", "JuicefsMount", "bin/control_juicefs.sh", "status");
            case "ef75532fa343515f1ac76c84694411e7de1cfe0654d8344b5c9ff1d02a809e26" ->
                matches(service, role, runner, "NACOS", "NacosServer", "bin/control_nacos.sh", "status", "standalone");
            case "31719a0ca58a8a716b9146ff57a5c3a580346aca1c4ac85cc6123ba2944fa4ea" ->
                matches(service, role, runner, "NGINX", "Nginx", "bin/control.sh", "status");
            case "debac29c5fdb19ea810af8244f592b74e29e04720b962296ac45e4a9559bedbc" ->
                matches(service, role, runner, "NGINX", "NginxExporter", "nginx-exporter/bin/nginx-exporter.sh", "status");
            case "09c4dbe7ffefdf262764f9dd0e2eb77bee7734f3e16775ee8c7b0dc002914c59" ->
                matches(service, role, runner, "OTELCOLLECTOR", "OtelCollector", "control.sh", "status");
            case "e537ba2408d1de3f6fe496a373d97997a638ec0acfd37accefd338c0ee09ca3e" ->
                matches(service, role, runner, "SEATUNNEL", "SeaTunnelMaster", "control.sh", "status", "master")
                        || matches(service, role, runner, "SEATUNNEL", "SeaTunnelWorker", "control.sh", "status", "worker");
            case "1dcb316cd414e12986ba66548218d354948df119bb6e45288345575a25e67e4b" ->
                matches(service, role, runner, "VALKEY", "ValkeyExporter", "control_valkey.sh", "status", "exporter")
                        || matches(service, role, runner, "VALKEY", "ValkeyMaster", "control_valkey.sh", "status", "master");
            default -> false;
        };
    }
}
