package com.datasophon.common.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class CacheUtilsTest {

    @Test
    void evictsOnlyTheLeastRecentlyAccessedEntryAtCapacity() {
        String prefix = "lru-test-";
        try {
            for (int i = 0; i < 4096; i++) {
                CacheUtils.put(prefix + i, i);
            }
            assertEquals(0, CacheUtils.getInteger(prefix + 0));
            assertTrue(CacheUtils.containsKey(prefix + 1));
            CacheUtils.put(prefix + 4096, 4096);
            assertFalse(CacheUtils.containsKey(prefix + 2));
            assertEquals(0, CacheUtils.get(prefix + 0));
            assertEquals(1, CacheUtils.get(prefix + 1));
            assertEquals(4096, CacheUtils.get(prefix + 4096));
        } finally {
            for (int i = 0; i <= 4096; i++) {
                CacheUtils.removeKey(prefix + i);
            }
        }
    }

    @Test
    void computesOnceForConcurrentCallersAndSupportsTypedAccess() throws Exception {
        Namespace namespace = Namespace.of("cache", "test");
        String key = namespace.toString();
        AtomicInteger calls = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(8)) {
            var results = new ArrayList<Future<String>>();
            for (int i = 0; i < 32; i++) {
                results.add(pool.submit(() -> CacheUtils.computeIfAbsent(key, k -> k + calls.incrementAndGet())));
            }
            for (var result : results) {
                assertEquals(key + "1", result.get());
            }
            assertEquals(1, calls.get());
            assertEquals(CacheUtils.getString(key), CacheUtils.get(namespace));
            CacheUtils.put(key, true);
            assertTrue(CacheUtils.getBoolean(key));
            CacheUtils.put(key, null);
            assertFalse(CacheUtils.containsKey(key));
        } finally {
            CacheUtils.removeKey(key);
        }
    }
}
