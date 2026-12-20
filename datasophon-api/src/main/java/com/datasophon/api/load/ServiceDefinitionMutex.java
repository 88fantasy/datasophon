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

package com.datasophon.api.load;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * JVM mutex for one frame service name. It is not a database row lock.
 * Callers that also lock rows must take the row lock first.
 */
public final class ServiceDefinitionMutex {

    private static final ConcurrentHashMap<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private ServiceDefinitionMutex() {
    }

    /** Keep cleanup, storage validation and cache publication serialized through transaction completion. */
    public static <T> T withTransactionLock(String frameCode, String serviceName, Supplier<T> action) {
        lock(frameCode, serviceName);
        boolean deferred = false;
        try {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        unlock(frameCode, serviceName);
                    }
                });
                deferred = true;
            }
            return action.get();
        } finally {
            if (!deferred) {
                unlock(frameCode, serviceName);
            }
        }
    }

    public static void lock(String frameCode, String serviceName) {
        LOCKS.computeIfAbsent(key(frameCode, serviceName), ignored -> new ReentrantLock()).lock();
    }

    public static void unlock(String frameCode, String serviceName) {
        ReentrantLock lock = LOCKS.get(key(frameCode, serviceName));
        if (lock != null && lock.isHeldByCurrentThread()) {
            lock.unlock();
        }
    }

    private static String key(String frameCode, String serviceName) {
        return frameCode + "\0" + serviceName;
    }
}
