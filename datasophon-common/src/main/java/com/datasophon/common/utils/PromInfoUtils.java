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

import com.datasophon.common.Constants;
import com.datasophon.common.http.JdkHttpClients;
import com.datasophon.common.model.PromMetricInfo;
import com.datasophon.common.model.PromResponceInfo;
import com.datasophon.common.model.PromResultInfo;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.alibaba.fastjson2.JSON;

/**
 * @Description:
 */
public class PromInfoUtils {

    private static final Logger log = LoggerFactory.getLogger(PromInfoUtils.class);

    public static List<PromResultInfo> getPrometheusMetrics(String promURL, String promQL) {

        String separator = promURL.contains("?") ? "&" : "?";
        String url = promURL + separator + Constants.QUERY + "=" + URLEncoder.encode(promQL, StandardCharsets.UTF_8);
        try (var response = JdkHttpClients.send(JdkHttpClients.request(url, 10_000).GET().build(), 10_000)) {
            response.requireSuccess();
            PromResponceInfo result = JSON.parseObject(response.text(), PromResponceInfo.class);
            if (result == null || !Constants.SUCCESS.equals(result.getStatus()) || result.getData() == null) {
                return null;
            }
            return result.getData().getResult();
        } catch (IOException | RuntimeException e) {
            log.error("Prometheus 请求失败 ({})", e.getClass().getSimpleName());
            return null;
        }
    }

    public static String getSinglePrometheusMetric(String promURL, String promQL) {
        List<PromResultInfo> result = getPrometheusMetrics(promURL, promQL);
        return result == null || result.isEmpty() ? null : result.get(0).getValue()[1];
    }

    public static void main(String[] args) {
        // List<PromResultInfo> windowsOsInfo = getWindowsInfo("http://10.0.50.225:9090/api/v1/query",
        // PromConstants.WINDOWS_OS_INFO);

        List<PromResultInfo> hadoop_nameNode_threads = getPrometheusMetrics("http://172.31.96.16:9090/api/v1/query",
                "up{job=\"hdfs\",instance=\"172.31.96.16:27001\"}");
        for (PromResultInfo hadoop_nameNode_thread : hadoop_nameNode_threads) {
            PromMetricInfo metric = hadoop_nameNode_thread.getMetric();
            log.info(metric.getName() + ":" + hadoop_nameNode_thread.getValue()[1]);
        }
    }

}
