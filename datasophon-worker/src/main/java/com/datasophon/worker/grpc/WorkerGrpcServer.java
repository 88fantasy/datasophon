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

package com.datasophon.worker.grpc;

import com.datasophon.grpc.api.GrpcConstants;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.grpc.Server;
import io.grpc.ServerBuilder;

/** Worker transport. Callback threads only dispatch, reply or answer Ping. */
public class WorkerGrpcServer {

    private static final Logger log = LoggerFactory.getLogger(WorkerGrpcServer.class);
    private static final int GRPC_THREAD_POOL_SIZE = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);

    // gRPC schedules transport callbacks here, including cancellation. Never reject at this layer.
    private final ExecutorService callbacks = Executors.newFixedThreadPool(GRPC_THREAD_POOL_SIZE,
            Thread.ofPlatform().daemon().name("worker-grpc-exec-", 0).factory());
    private final WorkerAdmission admission;
    private final Server server;

    public WorkerGrpcServer() {
        this(ServerBuilder.forPort(GrpcConstants.WORKER_GRPC_PORT), new WorkerAdmission());
    }

    WorkerGrpcServer(ServerBuilder<?> builder, WorkerAdmission admission) {
        this.admission = admission;
        this.server = builder.executor(callbacks).addService(admission).build();
    }

    public void start() throws IOException {
        try {
            server.start();
        } catch (IOException | RuntimeException e) {
            stop();
            throw e;
        }
        log.info("Worker gRPC server started on port {} (callbacks={})", server.getPort(), GRPC_THREAD_POOL_SIZE);
    }

    int port() {
        return server.getPort();
    }

    public void awaitTermination() throws InterruptedException {
        server.awaitTermination();
    }

    /** Stop new RPCs first. Keep callback capacity available until all cancellations are delivered. */
    public synchronized void stop() {
        if (callbacks.isShutdown()) {
            return;
        }
        server.shutdown();
        try {
            if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
                server.shutdownNow();
                if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("Worker gRPC transport did not terminate after forced shutdown");
                }
            }
        } catch (InterruptedException e) {
            server.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            admission.shutdown();
            callbacks.shutdown();
        }
        log.info("Worker gRPC server stopped");
    }
}
