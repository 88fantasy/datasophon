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
import com.datasophon.api.master.InspectionDispatcher;
import com.datasophon.common.utils.ExecResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** 固定顺序的巡检突发，随后提交同一批健康主机运维请求。 */
final class InspectionLoad {

    static void measure(WorkerCommandClient client, Path output) throws Exception {
        List<Integer> hosts = new ArrayList<>(IntStream.range(0, 40).boxed().toList());
        Collections.shuffle(hosts, new Random(57));
        try (var context = new AnnotationConfigApplicationContext(MasterAsyncConfig.class, InspectionDispatcher.class)) {
            var load = new InspectionLoad(client, context);
            List<String> samples = new ArrayList<>();
            samples.add("group,round,host,task,delay,queue_us,worker_heap_bytes,round_us,queue_peak,rejected,pending,inspection_peak,master_peak");
            load.run(hosts, "warmup", 0);
            for (int round = 1; round <= 3; round++) {
                samples.addAll(load.run(hosts, "normal", round));
                samples.addAll(load.run(hosts, "slow", round));
            }
            Files.write(output.resolve("samples.csv"), samples);
        }
    }

    private final WorkerCommandClient client;
    private final ThreadPoolTaskExecutor master;
    private final ThreadPoolTaskExecutor inspectionPool;
    private final InspectionDispatcher inspections;

    private InspectionLoad(WorkerCommandClient client, AnnotationConfigApplicationContext context) {
        this.client = client;
        master = context.getBean("masterExecutor", ThreadPoolTaskExecutor.class);
        inspectionPool = context.getBean("inspectionExecutor", ThreadPoolTaskExecutor.class);
        inspections = context.getBean(InspectionDispatcher.class);
    }

    private List<String> run(List<Integer> hosts, String group, int round) throws Exception {
        List<Future<?>> requests = new ArrayList<>();
        String[] samples = new String[60];
        int inspectionPeak = 0;
        int masterPeak = 0;
        var before = inspections.counts();
        int rejected = 0;
        int peak = 0;
        long start = System.nanoTime();
        for (int i = 0; i < 60; i++) {
            boolean inspection = i < hosts.size();
            int host = inspection ? hosts.get(i) : i - hosts.size() + 10;
            String delay = "slow".equals(group) && host < 10 ? "slow" : "normal";
            String key = group + "," + round + "," + host + "," + (inspection ? "inspect" : "operate") + "," + delay;
            int index = i;
            long submitted = System.nanoTime();
            try {
                Runnable request = () -> {
                    long queue = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - submitted);
                    String id = key.replace(',', '-');
                    ExecResult response = client.executeCmd("local", List.of("load", id, delay), 30);
                    assertThat(response.getExecResult()).as(id).isTrue();
                    String[] values = response.getExecOut().split(",");
                    assertThat(values[0]).isEqualTo(id);
                    long heap = Long.parseLong(values[1]);
                    assertThat(heap).isPositive();
                    samples[index] = key + "," + queue + "," + heap;
                };
                requests.add(inspection
                        ? inspections.submit(String.valueOf(host), start + TimeUnit.SECONDS.toNanos(30), request)
                        : master.submit(request));
                int queuedInspections = inspectionPool.getQueueSize();
                int queuedOperations = master.getQueueSize();
                peak = Math.max(peak, queuedInspections + queuedOperations);
                inspectionPeak = Math.max(inspectionPeak, queuedInspections);
                masterPeak = Math.max(masterPeak, queuedOperations);
            } catch (RejectedExecutionException e) {
                rejected++;
            }
        }
        try {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
            for (Future<?> request : requests) {
                request.get(end - System.nanoTime(), TimeUnit.NANOSECONDS);
            }
        } catch (TimeoutException e) {
            long pending = requests.stream().filter(request -> !request.isDone()).count();
            throw new AssertionError(group + " rejected=" + rejected + " pending=" + pending, e);
        }
        long elapsed = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start);
        var after = inspections.counts();
        rejected += Math.toIntExact(after.rejected() - before.rejected());
        assertThat(rejected).as(group + " rejected").isZero();
        assertThat(after.started() - before.started()).isEqualTo(40);
        assertThat(after.failed()).isEqualTo(before.failed());
        assertThat(samples).doesNotContainNull();
        assertThat(requests).hasSize(60);
        long pending = requests.stream().filter(request -> !request.isDone()).count();
        assertThat(pending).as(group + " pending").isZero();
        String summary = "," + elapsed + "," + peak + "," + rejected + "," + pending;
        String peaks = "," + inspectionPeak + "," + masterPeak;
        return List.of(samples).stream().map(sample -> sample + summary + peaks).toList();
    }
}
