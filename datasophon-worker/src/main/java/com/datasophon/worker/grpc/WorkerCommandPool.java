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

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;

/** A bounded queue for synchronous unary handlers. Never run a rejected task on a gRPC callback thread. */
final class WorkerCommandPool {

    private static final Logger LOG = LoggerFactory.getLogger(WorkerCommandPool.class);
    private final ThreadPoolExecutor executor;
    private long accepted;
    private long rejectedOverload;
    private long expiredBeforeStart;
    private long completed;
    private long timedOutInFlight;
    private int running;
    private int peakRunning;
    private int peakQueued;

    WorkerCommandPool(String name, int threads, int capacity) {
        executor = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS,
                capacity == 0 ? new SynchronousQueue<>() : new ArrayBlockingQueue<>(capacity),
                Thread.ofPlatform().daemon().name(name, 0).factory());
    }

    // accepted = inFlight + expiredBeforeStart + completed + timedOutInFlight.
    // A task handed to a thread but not yet started is in flight, no longer in the queue.
    record Snapshot(long accepted, long rejectedOverload, long expiredBeforeStart, long completed, long timedOutInFlight,
                    int running, int queued, int peakRunning, int peakQueued) {
        long inFlight() {
            return accepted - expiredBeforeStart - completed - timedOutInFlight;
        }
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(accepted, rejectedOverload, expiredBeforeStart, completed, timedOutInFlight,
                running, executor.getQueue().size(), peakRunning, peakQueued);
    }

    <T> void submit(StreamObserver<T> observer, T overload, Consumer<StreamObserver<T>> handler) {
        Task<T> task = new Task<>(observer, handler);
        if (!admit(task)) {
            reply(observer, overload, null);
        }
    }

    private synchronized boolean admit(Task<?> task) {
        try {
            executor.execute(task);
        } catch (RejectedExecutionException full) {
            rejectedOverload++;
            return false;
        }
        accepted++;
        peakQueued = Math.max(peakQueued, executor.getQueue().size());
        task.context.addListener(task, Runnable::run);
        return true;
    }

    private synchronized boolean start(Task<?> task) {
        task.context.removeListener(task);
        if (task.expired() || executor.isShutdown()) {
            expiredBeforeStart++;
            return false;
        }
        peakRunning = Math.max(peakRunning, ++running);
        return true;
    }

    private synchronized void finish(boolean cancelled) {
        running--;
        if (cancelled) {
            timedOutInFlight++;
        } else {
            completed++;
        }
    }

    void shutdown() {
        // A client may have disconnected while its write is still committing a receipt.
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                cancelOutstanding();
                if (!executor.awaitTermination(1, TimeUnit.SECONDS)) {
                    LOG.warn("Worker tasks still running at shutdown: {}", snapshot());
                }
            }
        } catch (InterruptedException e) {
            cancelOutstanding();
            Thread.currentThread().interrupt();
        }
    }

    private void cancelOutstanding() {
        for (Runnable queued : executor.shutdownNow()) {
            ((Task<?>) queued).expire();
        }
    }

    // Buffer the unary result until the handler returns. A transport exception must never re-enter a
    // handler's business catch block or cause a second response. gRPC also cancels Context on normal close.
    private final class Task<T> implements Runnable, Context.CancellationListener, StreamObserver<T> {
        private final Context context = Context.current();
        private final StreamObserver<T> observer;
        private final Consumer<StreamObserver<T>> handler;
        private T value;
        private Throwable error;
        private boolean complete;

        Task(StreamObserver<T> observer, Consumer<StreamObserver<T>> handler) {
            this.observer = observer;
            this.handler = handler;
        }

        boolean expired() {
            return context.isCancelled() || (context.getDeadline() != null && context.getDeadline().isExpired());
        }

        @Override
        public void cancelled(Context ignored) {
            // remove and dequeue are mutually exclusive. If dequeue won, start() rechecks the deadline.
            if (executor.remove(this)) {
                expire();
            }
        }

        void expire() {
            context.removeListener(this);
            synchronized (WorkerCommandPool.this) {
                expiredBeforeStart++;
            }
            reply(observer, null, Status.CANCELLED.asRuntimeException());
        }

        @Override
        public void run() {
            if (!start(this)) {
                reply(observer, null, Status.CANCELLED.asRuntimeException());
                return;
            }
            try {
                context.run(() -> handler.accept(this));
            } catch (RuntimeException e) {
                LOG.warn("Worker handler failed ({})", e.getClass().getSimpleName());
                error = Status.INTERNAL.asRuntimeException();
            } finally {
                boolean cancelled = expired() || (executor.isShutdown() && Thread.currentThread().isInterrupted());
                finish(cancelled);
                reply(observer, complete ? value : null, cancelled ? Status.CANCELLED.asRuntimeException() : error);
            }
        }

        @Override
        public void onNext(T response) {
            value = response;
        }

        @Override
        public void onError(Throwable failure) {
            error = failure;
        }

        @Override
        public void onCompleted() {
            complete = true;
        }
    }

    private static <T> void reply(StreamObserver<T> observer, T response, Throwable error) {
        try {
            if (error != null || response == null) {
                observer.onError(error != null ? error : Status.INTERNAL.asRuntimeException());
            } else {
                observer.onNext(response);
                observer.onCompleted();
            }
        } catch (RuntimeException closed) {
            LOG.debug("Worker RPC closed while replying ({})", closed.getClass().getSimpleName());
        }
    }
}
