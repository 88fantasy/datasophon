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

import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecuteCmdRequest;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;

/** 独立测试进程。只处理预设场景，不执行请求中的命令。 */
final class InspectionWorker extends WorkerCommandServiceGrpc.WorkerCommandServiceImplBase {

    private final ProcessHandle role;
    private final Path events;

    private InspectionWorker(long pid, Path events) {
        this.role = ProcessHandle.of(pid).orElseThrow();
        this.events = events;
    }

    public static void main(String[] args) throws Exception {
        if ("role".equals(args[0])) {
            // 角色的就绪探针独立于 gRPC，父进程关闭管道时自动退出。
            int probe;
            while ((probe = System.in.read()) != -1) {
                System.out.write(probe);
                System.out.flush();
            }
            return;
        }
        Path directory = Path.of(args[0]);
        Server server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(new InspectionWorker(Long.parseLong(args[1]), directory.resolve("events")))
                .build().start();
        try {
            Path pending = Files.writeString(directory.resolve("port.tmp"), String.valueOf(server.getPort()));
            Files.move(pending, directory.resolve("port"), StandardCopyOption.ATOMIC_MOVE);
            System.in.read();
        } finally {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Override
    public void executeCmd(ExecuteCmdRequest request, StreamObserver<ExecResultPb> reply) {
        try {
            String id = request.getCommands(1);
            String mode = request.getCommands(2);
            if ("load".equals(request.getCommands(0))) {
                Thread.sleep("slow".equals(mode) ? 100 : 5);
                Runtime runtime = Runtime.getRuntime();
                respond(reply, true, id + "," + (runtime.totalMemory() - runtime.freeMemory()));
                return;
            }
            if (!"probe/status".equals(request.getCommands(0))) {
                reply.onError(Status.INVALID_ARGUMENT.asRuntimeException());
                return;
            }
            record(id, "request");
            if ("timeout".equals(mode)) {
                reply.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());
                return;
            }
            record(id, "execute");
            boolean success = role.isAlive() && !"failure".equals(mode);
            if (success) {
                // 用追加记录模拟不可撤回的副作用。相同 id 再次执行时仍会产生第二条记录。
                record(id, "effect");
            }
            if ("lost".equals(mode)) {
                reply.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            record(id, "reply");
            if ("legacy".equals(mode)) {
                respond(reply, success, id);
            } else {
                reply.onNext(CommandReplyFixtures.noContractExit(success ? 0 : 3).toBuilder().setExecOut(id).build());
                reply.onCompleted();
            }
        } catch (IOException e) {
            reply.onError(Status.INTERNAL.withCause(e).asRuntimeException());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            reply.onError(Status.CANCELLED.asRuntimeException());
        }
    }

    private void record(String id, String event) throws IOException {
        Files.writeString(events, id + "," + event + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static void respond(StreamObserver<ExecResultPb> reply, boolean success, String value) {
        reply.onNext(ExecResultPb.newBuilder().setExecResult(success).setExecOut(value).build());
        reply.onCompleted();
    }
}
