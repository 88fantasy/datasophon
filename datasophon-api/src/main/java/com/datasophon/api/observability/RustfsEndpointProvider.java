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

package com.datasophon.api.observability;

import com.datasophon.api.exceptions.ServiceException;
import com.datasophon.common.http.JdkHttpClients;
import com.datasophon.common.utils.PropertyUtils;
import com.datasophon.common.utils.Sha256Utils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

@Component
public class RustfsEndpointProvider {

    private static final int TIMEOUT_MS = 5000;
    private static final int MAX_ATTEMPTS = 3;
    private static final String EMPTY_HASH = Sha256Utils.sha256Hex("");
    private static final String SIGNED_HEADERS = "host;x-amz-content-sha256;x-amz-date";
    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);

    public String getEndpoint() {
        String ip = PropertyUtils.getString("rustfs.ip");
        String port = PropertyUtils.getString("rustfs.port", "9000");
        return "http://" + ip + ":" + port;
    }

    public void ensureBucket(String endpoint, String bucket, String region) {
        URI target = bucketUri(endpoint, bucket);
        String accessKey = PropertyUtils.getString("rustfs.access_key");
        String secretKey = PropertyUtils.getString("rustfs.secret_key");
        if (accessKey == null || accessKey.isBlank() || secretKey == null || secretKey.isBlank()) {
            throw new ServiceException(400, "请配置 RustFS 访问凭据 rustfs.access_key 和 rustfs.secret_key");
        }
        String signingRegion = region == null || region.isBlank() ? "us-east-1" : region;
        String method = "PUT";
        int failures = 0;
        while (true) {
            String failure;
            HttpRequest request = signedRequest(method, target, signingRegion, accessKey, secretKey);
            try (var response = JdkHttpClients.send(request, TIMEOUT_MS)) {
                int status = response.statusCode();
                if (status / 100 == 2) {
                    return;
                }
                if (status == 409 && "PUT".equals(method)) {
                    String body = new String(response.body().readNBytes(64 * 1024), StandardCharsets.UTF_8);
                    if (body.contains("BucketAlreadyOwnedByYou")) {
                        return;
                    }
                    if (body.contains("BucketAlreadyExists")) {
                        method = "HEAD";
                        continue;
                    }
                }
                // A remote error body may echo credentials. Report only the operation and status.
                failure = "RustFS S3 " + method + " 桶请求失败，HTTP " + status;
                if (status != 408 && status != 429 && status / 100 != 5) {
                    throw new ServiceException(502, failure);
                }
            } catch (IOException e) {
                failure = "RustFS S3 " + method + " 桶请求网络异常";
            }
            if (++failures >= MAX_ATTEMPTS || Thread.currentThread().isInterrupted()) {
                throw new ServiceException(502, failure);
            }
            try {
                Thread.sleep(100L * failures);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ServiceException(502, "RustFS S3 桶请求被中断");
            }
        }
    }

    private static URI bucketUri(String endpoint, String bucket) {
        if (bucket == null || !bucket.matches("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$")) {
            throw new ServiceException(400, "RustFS S3 桶名不合法");
        }
        try {
            URI uri = URI.create(endpoint == null ? "" : endpoint);
            if (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && uri.getPort() != 0 && uri.getPort() <= 65535) {
                return URI.create(uri.toASCIIString().replaceFirst("/+$", "") + "/" + bucket);
            }
        } catch (IllegalArgumentException invalid) {
            // Do not include the untrusted endpoint in the error.
        }
        throw new ServiceException(400, "RustFS S3 端点必须是无用户信息、查询参数和片段的 HTTP(S) 地址");
    }

    private static HttpRequest signedRequest(String method, URI target, String region, String accessKey, String secretKey) {
        String timestamp = AMZ_DATE.format(Instant.now());
        String date = timestamp.substring(0, 8);
        String scope = date + "/" + region + "/s3/aws4_request";
        // Match the Host header emitted by the JDK, including only non-default ports.
        int defaultPort = "https".equalsIgnoreCase(target.getScheme()) ? 443 : 80;
        String host = target.getHost() + (target.getPort() == -1 || target.getPort() == defaultPort ? "" : ":" + target.getPort());
        String canonical = method + "\n" + target.getRawPath() + "\n\nhost:" + host
                + "\nx-amz-content-sha256:" + EMPTY_HASH + "\nx-amz-date:" + timestamp + "\n\n" + SIGNED_HEADERS + "\n" + EMPTY_HASH;
        String toSign = "AWS4-HMAC-SHA256\n" + timestamp + "\n" + scope + "\n" + Sha256Utils.sha256Hex(canonical);
        try {
            byte[] dayKey = hmac(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), date);
            byte[] signingKey = hmac(hmac(hmac(dayKey, region), "s3"), "aws4_request");
            String signature = HexFormat.of().formatHex(hmac(signingKey, toSign));
            return HttpRequest.newBuilder(target).timeout(Duration.ofMillis(TIMEOUT_MS))
                    .method(method, HttpRequest.BodyPublishers.noBody())
                    .header("x-amz-date", timestamp)
                    .header("x-amz-content-sha256", EMPTY_HASH)
                    .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + scope
                            + ", SignedHeaders=" + SIGNED_HEADERS + ", Signature=" + signature)
                    .build();
        } catch (IllegalArgumentException invalid) {
            throw new ServiceException(400, "RustFS S3 请求参数无效");
        } catch (GeneralSecurityException failure) {
            throw new ServiceException(502, "RustFS S3 请求签名失败");
        }
    }

    private static byte[] hmac(byte[] key, String value) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    }
}
