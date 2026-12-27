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

package com.datasophon.api.master;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/** One queued or running batch per host, shared by role, periodic host and delayed host checks. */
@Slf4j
@Component
public final class InspectionDispatcher {

    private enum BatchState {
        QUEUED, RUNNING, CANCELLED
    }

    private final Executor executor;
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final LongAdder started = new LongAdder();
    private final LongAdder skippedInFlight = new LongAdder();
    private final LongAdder skippedStale = new LongAdder();
    private final LongAdder rejected = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder cancelled = new LongAdder();

    public InspectionDispatcher(@Qualifier("inspectionExecutor") Executor executor) {
        this.executor = executor;
    }

    public record Counts(long started, long skippedInFlight, long skippedStale, long rejected, long failed, long cancelled) {
    }

    /** Per check, not per batch. Failed is a subset of started. Cancelled counts checks that never started. */
    public Counts counts() {
        return new Counts(started.sum(), skippedInFlight.sum(), skippedStale.sum(), rejected.sum(), failed.sum(), cancelled.sum());
    }

    static String hostKey(String hostname) {
        return String.valueOf(hostname).toLowerCase(Locale.ROOT);
    }

    public Future<Void> submit(String hostname, long deadlineNanos, Runnable check) {
        return submit(hostname, deadlineNanos, List.of(check));
    }

    // Keep sibling roles in one serial batch so the first role cannot exclude all the others.
    Future<Void> submit(String hostname, long deadlineNanos, List<Runnable> checks) {
        String key = hostKey(hostname);
        if (System.nanoTime() - deadlineNanos >= 0) {
            skippedStale.add(checks.size());
            return CompletableFuture.completedFuture(null);
        }
        if (!inFlight.add(key)) {
            skippedInFlight.add(checks.size());
            return CompletableFuture.completedFuture(null);
        }

        // FutureTask.done also runs on the cancelling thread, even if the RPC ignores interruption.
        // Only the winner can release the key. A running check retains it until the RPC actually exits.
        var state = new AtomicReference<>(BatchState.QUEUED);
        FutureTask<Void> task = new FutureTask<>(() -> {
            if (!state.compareAndSet(BatchState.QUEUED, BatchState.RUNNING)) {
                return null;
            }
            try {
                runChecks(key, deadlineNanos, checks, state);
            } finally {
                inFlight.remove(key);
            }
            return null;
        }) {
            @Override
            protected void done() {
                if (isCancelled() && state.getAndSet(BatchState.CANCELLED) == BatchState.QUEUED) {
                    if (executor instanceof ThreadPoolTaskExecutor pool) {
                        pool.getThreadPoolExecutor().remove(this);
                    }
                    inFlight.remove(key);
                    cancelled.add(checks.size());
                }
            }
        };
        try {
            executor.execute(task);
            return task;
        } catch (RejectedExecutionException e) {
            inFlight.remove(key);
            rejected.add(checks.size());
            return CompletableFuture.completedFuture(null);
        }
    }

    private void runChecks(String key, long deadlineNanos, List<Runnable> checks, AtomicReference<BatchState> state) {
        for (int i = 0; i < checks.size(); i++) {
            if (state.get() == BatchState.CANCELLED || Thread.currentThread().isInterrupted()) {
                cancelled.add(checks.size() - i);
                return;
            }
            if (System.nanoTime() - deadlineNanos >= 0) {
                skippedStale.add(checks.size() - i);
                return;
            }
            started.increment();
            try {
                checks.get(i).run();
            } catch (Throwable error) {
                failed.increment();
                log.error("Inspection failed for {}", key, error);
            }
        }
    }
}
