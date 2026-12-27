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

package com.datasophon.worker.utils;

import com.datasophon.common.Constants;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.http.JdkHttpClients;
import com.datasophon.common.utils.PropertyUtils;
import com.datasophon.common.utils.ShellUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;

import cn.hutool.core.io.FileUtil;

public class KerberosUtils {

    public static void downloadKeytabFromMaster(String principal, String keytabName) {
        String masterHost = PropertyUtils.getString(Constants.MASTER_HOST);
        String masterPort = PropertyUtils.getString(Constants.MASTER_WEB_PORT);
        Integer clusterId = PropertyUtils.getInt("clusterId");
        String hostname = CacheUtils.getString("hostname");

        try {
            downloadKeytab("http://" + masterHost + ":" + masterPort, clusterId, principal, keytabName, hostname, Path.of("/etc/security/keytab"));
        } catch (IOException e) {
            throw new UncheckedIOException("Keytab download failed", e);
        }
    }

    static void downloadKeytab(String master, int clusterId, String principal, String keytabName, String hostname, Path directory) throws IOException {
        if (keytabName.isBlank() || keytabName.contains("/") || keytabName.contains("\\") || ".".equals(keytabName) || "..".equals(keytabName)) {
            throw new IllegalArgumentException("Invalid keytab name");
        }
        String url = master + "/ddh/api/cluster/kerberos/downloadKeytab?clusterId=" + clusterId
                + "&principal=" + URLEncoder.encode(principal, StandardCharsets.UTF_8)
                + "&keytabName=" + URLEncoder.encode(keytabName, StandardCharsets.UTF_8)
                + "&hostname=" + URLEncoder.encode(hostname, StandardCharsets.UTF_8);
        try (var response = JdkHttpClients.send(JdkHttpClients.request(url, 30_000).GET().build(), 5_000)) {
            response.requireSuccess();
            // Role handlers skip existing keytabs. Only publish a complete, non-empty file.
            Path temp = Files.createTempFile(directory, ".keytab-", ".part");
            try {
                try (var out = Files.newOutputStream(temp)) {
                    if (response.body().transferTo(out) == 0) {
                        throw new IOException("Empty keytab response");
                    }
                }
                var attributes = Files.getFileAttributeView(temp, PosixFileAttributeView.class);
                if (attributes != null) {
                    attributes.setGroup(Files.readAttributes(directory, java.nio.file.attribute.PosixFileAttributes.class).group());
                    attributes.setPermissions(PosixFilePermissions.fromString("rw-r-----"));
                }
                Files.move(temp, directory.resolve(keytabName), StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    public static void createKeytabDir() {
        if (!FileUtil.exist("/etc/security/keytab/")) {
            FileUtil.mkdir("/etc/security/keytab/");
        }
        ShellUtils.execShell("chown -R root:hadoop /etc/security/keytab/");
        ShellUtils.execShell("chmod -R 770 /etc/security/keytab/");
    }
}
