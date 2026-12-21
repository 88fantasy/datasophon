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

package com.datasophon.api.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import com.datasophon.api.configuration.MasterAsyncConfig;
import com.datasophon.common.utils.ExecResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** 固定顺序的巡检突发，随后提交同一批健康主机运维请求。 */
final class InspectionLoad {

    private InspectionLoad() {
    }

    static void measure(WorkerCommandClient client, Path output) throws Exception {
        List<Integer> hosts = new ArrayList<>(IntStream.range(0, 40).boxed().toList());
        Collections.shuffle(hosts, new Random(57));
        ThreadPoolTaskExecutor pool = (ThreadPoolTaskExecutor) new MasterAsyncConfig().masterExecutor();
        try {
            List<String> samples = new ArrayList<>();
            samples.add("group,round,host,task,delay,queue_us,worker_heap_bytes,round_us,queue_peak,rejected,pending");
            run(client, pool, hosts, "warmup", 0);
            for (int round = 1; round <= 3; round++) {
                samples.addAll(run(client, pool, hosts, "normal", round));
                samples.addAll(run(client, pool, hosts, "slow", round));
            }
            Files.write(output.resolve("samples.csv"), samples);
        } finally {
            pool.shutdown();
        }
    }

    private static List<String> run(WorkerCommandClient client, ThreadPoolTaskExecutor pool, List<Integer> hosts,
                                    String group, int round) throws Exception {
        List<CompletableFuture<String>> requests = new ArrayList<>();
        int rejected = 0;
        int peak = 0;
        long start = System.nanoTime();
        for (int i = 0; i < 60; i++) {
            boolean inspection = i < hosts.size();
            int host = inspection ? hosts.get(i) : i - hosts.size() + 10;
            String delay = "slow".equals(group) && host < 10 ? "slow" : "normal";
            String key = group + "," + round + "," + host + "," + (inspection ? "inspect" : "operate") + "," + delay;
            long submitted = System.nanoTime();
            try {
                requests.add(CompletableFuture.supplyAsync(() -> {
                    long queue = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - submitted);
                    String id = key.replace(',', '-');
                    ExecResult response = client.executeCmd("local", List.of("load", id, delay), 30);
                    assertThat(response.getExecResult()).as(id).isTrue();
                    String[] values = response.getExecOut().split(",");
                    assertThat(values[0]).isEqualTo(id);
                    long heap = Long.parseLong(values[1]);
                    assertThat(heap).isPositive();
                    return key + "," + queue + "," + heap;
                }, pool));
                peak = Math.max(peak, pool.getQueueSize());
            } catch (RejectedExecutionException e) {
                rejected++;
            }
        }
        try {
            CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).get(35, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            long pending = requests.stream().filter(request -> !request.isDone()).count();
            throw new AssertionError(group + " rejected=" + rejected + " pending=" + pending, e);
        }
        long elapsed = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start);
        assertThat(rejected).as(group + " rejected").isZero();
        assertThat(requests).hasSize(60);
        long pending = requests.stream().filter(request -> !request.isDone()).count();
        assertThat(pending).as(group + " pending").isZero();
        String summary = "," + elapsed + "," + peak + "," + rejected + "," + pending;
        return requests.stream().map(request -> request.join() + summary).toList();
    }
}
