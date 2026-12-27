package com.datasophon.common.http;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** JDK 21 completes ofInputStream at the headers. Bound each subsequent blocking read, not total transfer time. */
final class ReadTimeoutInputStream extends FilterInputStream {

    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("http-read-timeout").factory());

    static {
        TIMER.setRemoveOnCancelPolicy(true);
    }

    private final long timeoutMs;

    ReadTimeoutInputStream(InputStream input, Duration timeout) {
        super(input);
        this.timeoutMs = timeout.toMillis();
    }

    @Override
    public int read() throws IOException {
        byte[] single = new byte[1];
        return read(single, 0, 1) == -1 ? -1 : Byte.toUnsignedInt(single[0]);
    }

    @Override
    public int read(byte[] bytes, int off, int len) throws IOException {
        // Cancelling a scheduled task cannot stop one already running. Only the winner
        // may finish this read, so a stale alarm cannot close the next read's stream.
        var pending = new AtomicBoolean(true);
        var alarm = TIMER.schedule(() -> {
            if (pending.compareAndSet(true, false)) {
                in.close();
            }
            return null;
        }, timeoutMs, TimeUnit.MILLISECONDS);
        try {
            return in.read(bytes, off, len);
        } finally {
            alarm.cancel(false);
            if (!pending.compareAndSet(true, false)) {
                throw new HttpTimeoutException("HTTP body read timed out");
            }
        }
    }
}
