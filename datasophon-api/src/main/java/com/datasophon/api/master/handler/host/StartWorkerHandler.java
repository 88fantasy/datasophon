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

import com.datasophon.api.load.Application;
import com.datasophon.api.utils.CommonUtils;
import com.datasophon.api.utils.MinaUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.enums.InstallState;
import com.datasophon.common.enums.OsType;
import com.datasophon.common.model.HostInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.HostUtils;
import com.datasophon.common.utils.JschUtils;
import com.datasophon.common.utils.OsUtils;
import com.datasophon.common.utils.PropertyUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jcraft.jsch.Session;

public class StartWorkerHandler implements DispatcherWorkerHandler {

    private static final Logger logger = LoggerFactory.getLogger(StartWorkerHandler.class);

    private Integer clusterId;

    public StartWorkerHandler(Integer clusterId) {
        this.clusterId = clusterId;
    }

    @Override
    public boolean handle(Session session, HostInfo hostInfo) throws UnknownHostException {
        String installPath = Constants.INSTALL_PATH;
        String workerPropertiesPath = installPath + "/datasophon-worker/conf/worker.properties";
        String legacyLocalPropertiesPath = installPath + "/datasophon-worker/conf/worker.local.properties";
        String masterIp = HostUtils.getLocalIp();
        String serverPort = Application.getProperty("server.port", "8080");
        Map<String, String> overrides = buildWorkerOverrides(
                hostInfo,
                clusterId,
                masterIp,
                serverPort,
                Constants.NEXUS_ENABLE,
                Constants.NEXUS_IP,
                Constants.NEXUS_PORT,
                Constants.NEXUS_USERNAME,
                Constants.NEXUS_PASSWORD,
                PropertyUtils.getString(Constants.DB_IP, "127.0.0.1"),
                PropertyUtils.getString(Constants.DB_PORT, "3306"),
                PropertyUtils.getString(Constants.DB_NAME, "datasophon"),
                PropertyUtils.getString(Constants.DB_USERNAME, "root"),
                PropertyUtils.getString(Constants.DB_PASSWORD, ""));

        String baseContent = readBaseWorkerProperties(session, workerPropertiesPath);
        String mergedContent = mergeWorkerProperties(baseContent, overrides);

        ExecResult result = ExecResult.error("修改配置文件失败");
        try {
            byte[] bytes = mergedContent.getBytes(StandardCharsets.UTF_8);
            result = JschUtils.sendInputStream(session,
                    new ByteArrayInputStream(bytes), workerPropertiesPath, 5, true);
        } catch (Exception e) {
            logger.error(e.getMessage(), e);
        }

        if (!result.isSuccess()) {
            logger.error("worker.properties update failed, {}", result.getErrorTraceMessage());
            hostInfo.setErrMsg("worker.properties update failed");
            hostInfo.setMessage("覆盖配置文件失败");
            CommonUtils.updateInstallState(InstallState.FAILED, hostInfo);
            return false;
        }
        MinaUtils.execCmdWithResult(session, "chmod 600 " + workerPropertiesPath);
        MinaUtils.execCmdWithResult(session, "rm -f " + legacyLocalPropertiesPath);

        // osType
        String osStr = MinaUtils.execCmdWithResult(session, Constants.OS_VERSION_CMD);
        OsType osType = OsUtils.getOs(osStr);
        String addServiceCmd = "chkconfig --add datasophon-worker";
        if (OsType.isUnbuntu(osType)) {
            addServiceCmd = "update-rc.d datasophon-worker defaults 90";
        }

        // Initialize environment
        MinaUtils.execCmdWithResult(session, "ulimit -n 102400");
        MinaUtils.execCmdWithResult(session, "sysctl -w vm.max_map_count=2000000");
        // Set startup and self start
        MinaUtils.execCmdWithResult(session,
                "\\cp " + installPath + "/datasophon-worker/script/datasophon-worker /etc/rc.d/init.d/");
        MinaUtils.execCmdWithResult(session, "chmod +x /etc/rc.d/init.d/datasophon-worker");

        MinaUtils.execCmdWithResult(session, addServiceCmd);
        MinaUtils.execCmdWithResult(session,
                "\\cp " + installPath + "/datasophon-worker/script/datasophon-env.sh /etc/profile.d/");
        MinaUtils.execCmdWithResult(session, ". /etc/profile.d/datasophon-env.sh");
        hostInfo.setMessage("开始启动worker");
        MinaUtils.execCmdWithResult(session, "service datasophon-worker restart");
        hostInfo.setProgress(75);
        hostInfo.setCreateTime(new Date());

        logger.info("end dispatcher host agent :{}", hostInfo.getHostname());
        return true;
    }

    private String readBaseWorkerProperties(Session session, String workerPropertiesPath) {
        String remoteContent = MinaUtils.execCmdWithResult(session, "cat " + workerPropertiesPath);
        if (remoteContent != null && !remoteContent.isBlank() && !remoteContent.contains("No such file")) {
            return remoteContent;
        }
        String ddhHome = System.getenv("DDH_HOME");
        Path localTemplate = Path.of(ddhHome != null && !ddhHome.isBlank() ? ddhHome : ".", "conf", "worker.properties");
        if (Files.isRegularFile(localTemplate)) {
            try {
                return Files.readString(localTemplate, StandardCharsets.UTF_8);
            } catch (IOException e) {
                logger.warn("Failed to read local worker.properties template: {}", localTemplate, e);
            }
        }
        return "";
    }

    static Map<String, String> buildWorkerOverrides(
                                                    HostInfo hostInfo,
                                                    Integer clusterId,
                                                    String masterIp,
                                                    String serverPort,
                                                    Boolean nexusEnabled,
                                                    String nexusIp,
                                                    Integer nexusPort,
                                                    String nexusUsername,
                                                    String nexusPassword,
                                                    String mysqlIp,
                                                    String mysqlPort,
                                                    String mysqlDatabase,
                                                    String mysqlUsername,
                                                    String mysqlPassword) {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("masterHost", nullToEmpty(masterIp));
        overrides.put("server.port", nullToEmpty(serverPort));
        overrides.put("clusterId", clusterId == null ? "" : String.valueOf(clusterId));
        overrides.put("worker.hostname", nullToEmpty(hostInfo.getHostname()));
        overrides.put("worker.ip", nullToEmpty(hostInfo.getIp()));
        overrides.put("nexus.enable", nexusEnabled == null ? "false" : String.valueOf(nexusEnabled));
        overrides.put("nexus.ip", resolveRemoteAddress(nexusIp, masterIp));
        overrides.put("nexus.port", nexusPort == null ? "" : String.valueOf(nexusPort));
        overrides.put("nexus.username", nullToEmpty(nexusUsername));
        overrides.put("nexus.password", nullToEmpty(nexusPassword));
        overrides.put(Constants.DB_IP, resolveRemoteAddress(mysqlIp, masterIp));
        overrides.put(Constants.DB_PORT, nullToEmpty(mysqlPort));
        overrides.put(Constants.DB_NAME, nullToEmpty(mysqlDatabase));
        overrides.put(Constants.DB_USERNAME, nullToEmpty(mysqlUsername));
        overrides.put(Constants.DB_PASSWORD, nullToEmpty(mysqlPassword));
        return overrides;
    }

    static String mergeWorkerProperties(String baseContent, Map<String, String> overrides) {
        StringBuilder merged = new StringBuilder();
        Set<String> writtenKeys = new HashSet<>();
        if (baseContent != null && !baseContent.isEmpty()) {
            String[] lines = baseContent.split("\\r?\\n", -1);
            int limit = lines.length;
            if (limit > 0 && lines[limit - 1].isEmpty()) {
                limit--;
            }
            for (int i = 0; i < limit; i++) {
                String line = lines[i];
                String key = extractPropertyKey(line);
                if (key != null && overrides.containsKey(key)) {
                    if (writtenKeys.add(key)) {
                        merged.append(formatPropertyLine(key, overrides.get(key))).append('\n');
                    }
                } else {
                    merged.append(line).append('\n');
                }
            }
        }
        for (Map.Entry<String, String> entry : overrides.entrySet()) {
            if (writtenKeys.add(entry.getKey())) {
                merged.append(formatPropertyLine(entry.getKey(), entry.getValue())).append('\n');
            }
        }
        return merged.toString();
    }

    private static String extractPropertyKey(String line) {
        if (line == null) {
            return null;
        }
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
            return null;
        }
        int sep = -1;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '=' || c == ':') {
                sep = i;
                break;
            }
        }
        if (sep <= 0) {
            return null;
        }
        return trimmed.substring(0, sep).trim();
    }

    private static String formatPropertyLine(String key, String value) {
        Properties single = new Properties();
        single.setProperty(key, nullToEmpty(value));
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            single.store(out, null);
            String rendered = out.toString(StandardCharsets.ISO_8859_1);
            for (String line : rendered.split("\\r?\\n")) {
                if (!line.isEmpty() && !line.startsWith("#")) {
                    return line;
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize worker property: " + key, e);
        }
        return key + "=";
    }

    private static String resolveRemoteAddress(String value, String masterIp) {
        if (value == null || value.isBlank() || isLoopback(value.trim())) {
            return nullToEmpty(masterIp);
        }
        return value.trim();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static boolean isLoopback(String value) {
        return "127.0.0.1".equals(value) || "localhost".equalsIgnoreCase(value);
    }
}
