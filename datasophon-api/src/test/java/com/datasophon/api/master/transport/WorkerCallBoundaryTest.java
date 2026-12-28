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

package com.datasophon.api.master.transport;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Set;

import org.junit.jupiter.api.Test;

class WorkerCallBoundaryTest {

    @Test
    void onlyTransportMayReferenceTheConcreteWorkerClient() throws IOException {
        Path main = Path.of("src/main");
        Path api = main.resolve("java/com/datasophon/api");
        Path client = api.resolve("grpc/WorkerCommandClient.java");
        Path adapter = api.resolve("master/transport/GrpcWorkerCallAdapter.java");
        Set<Path> documentation = Set.of(api.resolve("grpc/WorkerEndpoint.java"), api.resolve("grpc/WorkerOfflineEvent.java"),
                api.resolve("grpc/WorkerRegistry.java"));
        assertThat(client).isRegularFile();
        assertThat(adapter).isRegularFile();
        var violations = new ArrayList<Path>();
        try (var files = Files.walk(main)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                if (file.equals(client) || file.equals(adapter)) {
                    continue;
                }
                // Match ASCII names even in non-UTF-8 resources. Only these three Javadoc links are exempt.
                String source = Files.readString(file, StandardCharsets.ISO_8859_1);
                if (documentation.contains(file)) {
                    source = source.replace("{@link WorkerCommandClient}", "").replace("{@link WorkerCommandClient#getStub}", "");
                }
                if (source.contains("WorkerCommandClient") || source.contains("workerCommandClient")) {
                    violations.add(file);
                }
            }
        }
        assertThat(violations).as("Worker calls must use WorkerCallAdapter").isEmpty();
    }
}
