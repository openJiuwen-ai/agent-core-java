/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.store.kv;

import com.openjiuwen.core.foundation.store.BasedKVStorePipeline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mirrors Python's {@code RedisStore} behavior in
 * {@code openjiuwen/extensions/store/kv/redis_store.py}.
 */
class RedisStoreTest {

    @Test
    void basicCrudAndPrefixOperationsWork() {
        RedisStore store = new RedisStore(new FakeRedisClient());

        byte[] bytes = new byte[]{1, 2, 3};
        store.set("user:1", "alice").join();
        store.set("user:2", bytes).join();
        store.set("other:1", "ignored").join();

        assertEquals("alice", store.get("user:1").join());
        assertArrayEquals(bytes, (byte[]) store.get("user:2").join());
        assertTrue(store.exists("user:1").join());

        Map<String, Object> byPrefix = store.getByPrefix("user:").join();
        assertEquals(2, byPrefix.size());
        assertEquals("alice", byPrefix.get("user:1"));
        assertArrayEquals(bytes, (byte[]) byPrefix.get("user:2"));

        store.deleteByPrefix("user:", 1).join();
        assertFalse(store.exists("user:1").join());
        assertFalse(store.exists("user:2").join());
        assertTrue(store.exists("other:1").join());
    }

    @Test
    void exclusiveSetMgetAndBatchDeleteFollowRedisSemantics() throws InterruptedException {
        RedisStore store = new RedisStore(new FakeRedisClient());

        assertTrue(store.exclusiveSet("lock", "first", 1).join());
        assertFalse(store.exclusiveSet("lock", "second", 1).join());

        Thread.sleep(1050L);

        assertTrue(store.exclusiveSet("lock", "second", 1).join());
        store.set("k1", "v1").join();
        store.set("k2", "v2").join();

        assertEquals(Arrays.asList("v1", null, "second"), store.mget(List.of("k1", "missing", "lock")).join());
        assertEquals(2, store.batchDelete(List.of("k1", "missing", "k2"), 1).join());
        assertNull(store.get("k1").join());
        assertNull(store.get("k2").join());
    }

    @Test
    void pipelineAndRefreshTtlUseTheStoreContract() throws InterruptedException {
        RedisStore store = new RedisStore(new FakeRedisClient());

        BasedKVStorePipeline pipeline = store.pipeline();
        pipeline.set("pipe:ttl", "value", 1).join();
        pipeline.set("pipe:stable", "stable", null).join();
        pipeline.get("pipe:ttl").join();
        pipeline.exists("pipe:stable").join();

        List<Object> results = pipeline.execute().join();
        assertEquals(4, results.size());
        assertEquals("value", results.get(2));
        assertEquals(Boolean.TRUE, results.get(3));

        Thread.sleep(480L);
        store.refreshTtl(List.of("pipe:ttl"), 2);
        Thread.sleep(600L);
        assertTrue(store.exists("pipe:ttl").join());

        Thread.sleep(1600L);
        assertFalse(store.exists("pipe:ttl").join());
    }

    @Test
    void clusterDetectionAndRefreshFailuresAreHandled() {
        assertTrue(new RedisStore(new FakeRedisClusterClient()).isCluster());
        assertFalse(new RedisStore(new FakeRedisClient()).isCluster());

        RedisStore failingStore = new RedisStore(new ExplodingRedisClient());
        failingStore.set("volatile", "value").join();
        assertDoesNotThrow(() -> failingStore.refreshTtl(List.of("volatile"), 5));
    }

    @Test
    void getPreservesBinaryValuesLikeJedisByteApi() {
        RedisStore store = new RedisStore(new JedisLikeBinaryClient());
        byte[] serialized = new byte[]{(byte) 0xAC, (byte) 0xED, 0, 5, 0x7B};

        store.set("blob-key", serialized).join();

        assertArrayEquals(serialized, (byte[]) store.get("blob-key").join());
    }

    @Test
    void closeDoesNotReleaseExternalRedisClientByDefault() {
        CloseableRedisClient redisClient = new CloseableRedisClient();
        RedisStore store = new RedisStore(redisClient);

        store.close();

        assertEquals(0, redisClient.closeCount());
    }

    @Test
    void closeReleasesOwnedRedisClient() {
        CloseableRedisClient redisClient = new CloseableRedisClient();
        RedisStore store = new RedisStore(redisClient, true);

        store.close();

        assertEquals(1, redisClient.closeCount());
    }

    @Test
    void prefixScanPrefersCursorScanOverKeysOnJedisPooledLikeClients() {
        JedisPooledLikeStandaloneClient redisClient = new JedisPooledLikeStandaloneClient();
        RedisStore store = new RedisStore(redisClient);
        store.set("ckpt:1", "a").join();
        store.set("ckpt:2", "b").join();
        store.set("other:1", "c").join();

        Map<String, Object> byPrefix = store.getByPrefix("ckpt:").join();

        assertEquals(Map.of("ckpt:1", "a", "ckpt:2", "b"), byPrefix);
        assertEquals(0, redisClient.keysCalls.get());
        assertTrue(redisClient.scanIterationCalls.get() > 0);

        store.deleteByPrefix("ckpt:", 10).join();
        assertEquals(0, redisClient.keysCalls.get());
        assertFalse(store.exists("ckpt:1").join());
        assertTrue(store.exists("other:1").join());
    }

    @Test
    void prefixScanMergesMultipleScanIterationBatches() {
        JedisPooledLikeStandaloneClient redisClient =
                new JedisPooledLikeStandaloneClient(JedisPooledLikeStandaloneClient.IterationMode.MULTI_BATCH);
        RedisStore store = new RedisStore(redisClient);
        store.set("ckpt:1", "a").join();
        store.set("ckpt:2", "b").join();
        store.set("ckpt:3", "c").join();
        store.set("other:1", "d").join();

        Map<String, Object> byPrefix = store.getByPrefix("ckpt:").join();

        assertEquals(Map.of("ckpt:1", "a", "ckpt:2", "b", "ckpt:3", "c"), byPrefix);
        assertEquals(0, redisClient.keysCalls.get());
        assertEquals(1, redisClient.scanIterationCalls.get());
    }

    @Test
    void prefixScanTreatsIterationCompletedOnFirstCheckAsEmptyAuthoritativeResult() {
        JedisPooledLikeStandaloneClient redisClient = new JedisPooledLikeStandaloneClient(
                JedisPooledLikeStandaloneClient.IterationMode.COMPLETED_ON_FIRST_CHECK);
        RedisStore store = new RedisStore(redisClient);
        store.set("ckpt:1", "a").join();

        assertTrue(store.getByPrefix("ckpt:").join().isEmpty());
        assertEquals(0, redisClient.keysCalls.get());
        assertEquals(1, redisClient.scanIterationCalls.get());
        assertEquals(0, redisClient.lastIteration.nextBatchCalls);
    }

    @Test
    void prefixScanFallsBackWhenScanIterationTerminatesMidway() {
        List<JedisPooledLikeStandaloneClient.IterationMode> failingModes = List.of(
                JedisPooledLikeStandaloneClient.IterationMode.TRUNCATED_NULL_BATCH,
                JedisPooledLikeStandaloneClient.IterationMode.TRUNCATED_THROW_BATCH,
                JedisPooledLikeStandaloneClient.IterationMode.ITERATION_THROWS);
        for (JedisPooledLikeStandaloneClient.IterationMode mode : failingModes) {
            JedisPooledLikeStandaloneClient redisClient = new JedisPooledLikeStandaloneClient(mode);
            RedisStore store = new RedisStore(redisClient);
            store.set("ckpt:1", "a").join();
            store.set("ckpt:2", "b").join();
            store.set("ckpt:3", "c").join();
            store.set("other:1", "d").join();

            Map<String, Object> byPrefix = store.getByPrefix("ckpt:").join();

            assertEquals(Map.of("ckpt:1", "a", "ckpt:2", "b", "ckpt:3", "c"), byPrefix,
                    "truncated scan iteration must fall back instead of returning partial keys for " + mode);
            assertTrue(redisClient.keysCalls.get() > 0, "fallback keys() should be used for " + mode);

            store.deleteByPrefix("ckpt:", 10).join();
            assertFalse(store.exists("ckpt:1").join());
            assertFalse(store.exists("ckpt:2").join());
            assertFalse(store.exists("ckpt:3").join());
            assertTrue(store.exists("other:1").join());
        }
    }

    @Test
    void fallbackWritesBinaryValueWithExpiryExactlyOnce() {
        class Client extends FakeRedisClient {
            int writes;

            public void set(byte[] key, byte[] value, int ttl) {
                writes++;
                super.set(new String(key, StandardCharsets.UTF_8), value, false, ttl);
            }

            @Override
            public void set(String key, Object value) {
                writes++;
                super.set(key, value);
            }
        }
        Client client = new Client();
        var batch = new RedisStore(client).pipeline();
        batch.set("blob", new byte[]{1, 2}, 60).join();
        batch.execute().join();
        assertEquals(1, client.writes);
        assertArrayEquals(new byte[]{1, 2}, (byte[]) client.get("blob"));
        assertTrue(((FakeRedisClient) client).expiryAt.containsKey("blob"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"first", "second", "both", "sync", "missing"})
    void pipelineRejectsInvalidRepliesWithoutReplayingCommands(String fault) {
        var client = new BatchClient(fault);
        var batch = new RedisStore(client).pipeline();
        batch.set("type", "json", null).join();
        batch.set("blob", new byte[]{1}, 30).join();

        CompletionException error = assertThrows(CompletionException.class, () -> batch.execute().join());
        assertTrue(error.getCause() instanceof IllegalStateException);
        assertEquals(2, client.commands);
        assertEquals(1, client.syncs);
        assertTrue(((FakeRedisClient) client).values.isEmpty());
    }

    @Test
    void unsupportedOperationFallsBackBeforeEnqueueingFirstCommand() {
        var client = new BatchClient("unused");
        var batch = new RedisStore(client).pipeline();
        batch.set("type", "json", null).join();
        batch.exists("type").join();
        assertEquals(Arrays.asList(null, true), batch.execute().join());
        assertEquals(0, client.commands);
        assertEquals(0, client.syncs);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyUnsupportedPipelineAcquisitionFallsBack(boolean unsupported) {
        RuntimeException failure = unsupported ? new UnsupportedOperationException("no pipeline")
                : new IllegalStateException("connection failed");
        FakeRedisClient client = new FakeRedisClient() {
            @Override
            public FakeRedisPipeline pipeline() {
                throw failure;
            }
        };
        var batch = new RedisStore(client).pipeline();
        batch.set("type", "json", null).join();
        if (unsupported) {
            batch.execute().join();
            assertEquals("json", client.get("type"));
        } else {
            CompletionException error = assertThrows(CompletionException.class, () -> batch.execute().join());
            assertEquals(failure, error.getCause().getCause());
            assertTrue(client.values.isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fallsBackBeforeEnqueueWhenPipelineCannotReturnReplies(boolean hasVoidSync) {
        class PipelineWithoutSync {
            int commands;

            public void set(String key, Object value) {
                commands++;
            }
        }
        class PipelineWithVoidSync extends PipelineWithoutSync {
            public void sync() {
                throw new AssertionError("A void sync must not be called");
            }
        }
        var pipeline = hasVoidSync ? new PipelineWithVoidSync() : new PipelineWithoutSync();
        class Client {
            final Map<String, Object> values = new ConcurrentHashMap<>();
            int acquisitions;
            int writes;

            public Object pipeline() {
                acquisitions++;
                return pipeline;
            }

            public void set(String key, Object value) {
                writes++;
                values.put(key, value);
            }
        }
        var client = new Client();
        var batch = new RedisStore(client).pipeline();
        batch.set("type", "json", null).join();

        batch.execute().join();

        assertEquals(1, client.acquisitions);
        assertEquals(0, pipeline.commands);
        assertEquals(1, client.writes);
        assertEquals("json", client.values.get("type"));
    }

    static class BatchClient extends FakeRedisClient {
        private final String fault;
        private int commands;
        private int syncs;

        BatchClient(String fault) {
            this.fault = fault;
        }

        @Override
        public FakeRedisPipeline pipeline() {
            return new FakeRedisPipeline(this) {
                public void set(String key, String value) {
                    commands++;
                }

                public void setex(byte[] key, int ttl, byte[] value) {
                    assertEquals(30, ttl);
                    commands++;
                }

                @Override
                public List<Object> execute() {
                    syncs++;
                    var refused = new IllegalStateException("refused");
                    return switch (fault) {
                        case "first" -> List.of(refused, "OK");
                        case "second" -> List.of("OK", refused);
                        case "both" -> List.of(refused, refused);
                        case "missing" -> List.of("OK");
                        case "sync" -> throw refused;
                        default -> throw new AssertionError("pipeline should not run");
                    };
                }
            };
        }
    }

    static class FakeRedisClient {
        private final Map<String, Object> values = new ConcurrentHashMap<>();
        private final Map<String, Long> expiryAt = new ConcurrentHashMap<>();

        public void set(String key, Object value) {
            cleanup(key);
            values.put(key, value);
            expiryAt.remove(key);
        }

        public void set(byte[] key, byte[] value) {
            set(new String(key, StandardCharsets.UTF_8), value);
        }

        public boolean set(String key, Object value, boolean nx, Integer expiry) {
            cleanup(key);
            if (nx && values.containsKey(key)) {
                return false;
            }
            values.put(key, value);
            if (expiry != null && expiry > 0) {
                expiryAt.put(key, System.currentTimeMillis() + expiry * 1000L);
            } else {
                expiryAt.remove(key);
            }
            return true;
        }

        public Object get(String key) {
            cleanup(key);
            return values.get(key);
        }

        public byte[] get(byte[] key) {
            Object value = get(new String(key, StandardCharsets.UTF_8));
            return value instanceof byte[] bytes ? bytes : null;
        }

        public long exists(String key) {
            cleanup(key);
            return values.containsKey(key) ? 1L : 0L;
        }

        public long delete(String... keys) {
            long deleted = 0L;
            for (String key : keys) {
                cleanup(key);
                if (values.remove(key) != null) {
                    expiryAt.remove(key);
                    deleted++;
                }
            }
            return deleted;
        }

        public List<Object> mget(String... keys) {
            List<Object> valueList = new ArrayList<>(keys.length);
            for (String key : keys) {
                valueList.add(get(key));
            }
            return valueList;
        }

        public List<String> scanIter(String pattern) {
            String prefix = pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern;
            List<String> keys = new ArrayList<>();
            for (String key : new ArrayList<>(values.keySet())) {
                cleanup(key);
                if (this.values.containsKey(key) && key.startsWith(prefix)) {
                    keys.add(key);
                }
            }
            keys.sort(String::compareTo);
            return keys;
        }

        public boolean expire(String key, int ttlSeconds) {
            cleanup(key);
            if (!values.containsKey(key)) {
                return false;
            }
            expiryAt.put(key, System.currentTimeMillis() + ttlSeconds * 1000L);
            return true;
        }

        public FakeRedisPipeline pipeline() {
            return new FakeRedisPipeline(this);
        }

        private void cleanup(String key) {
            Long expiresAt = expiryAt.get(key);
            if (expiresAt != null && expiresAt <= System.currentTimeMillis()) {
                values.remove(key);
                expiryAt.remove(key);
            }
        }
    }

    /**
     * Mimics Jedis 7 {@code JedisPooled}: exposes {@code keys(String)} and
     * {@code scanIteration(int, String)} but no single-argument {@code scanIter(String)}.
     * Prefix scans must use cursor-based SCAN rather than falling into KEYS.
     */
    static final class JedisPooledLikeStandaloneClient {
        enum IterationMode {
            SINGLE_BATCH,
            MULTI_BATCH,
            COMPLETED_ON_FIRST_CHECK,
            TRUNCATED_NULL_BATCH,
            TRUNCATED_THROW_BATCH,
            ITERATION_THROWS
        }

        private static final int BATCH_SIZE = 2;

        final Map<String, Object> values = new ConcurrentHashMap<>();
        final AtomicInteger keysCalls = new AtomicInteger();
        final AtomicInteger scanIterationCalls = new AtomicInteger();
        final IterationMode iterationMode;
        volatile FakeScanIteration lastIteration;

        JedisPooledLikeStandaloneClient() {
            this(IterationMode.SINGLE_BATCH);
        }

        JedisPooledLikeStandaloneClient(IterationMode iterationMode) {
            this.iterationMode = iterationMode;
        }

        public String set(String key, Object value) {
            values.put(key, value);
            return "OK";
        }

        public Object get(String key) {
            return values.get(key);
        }

        public boolean exists(String key) {
            return values.containsKey(key);
        }

        public long del(String... keys) {
            long deleted = 0L;
            for (String key : keys) {
                if (values.remove(key) != null) {
                    deleted++;
                }
            }
            return deleted;
        }

        public Set<String> keys(String pattern) {
            keysCalls.incrementAndGet();
            return new LinkedHashSet<>(matching(pattern));
        }

        public FakeScanIteration scanIteration(int count, String pattern) {
            scanIterationCalls.incrementAndGet();
            if (iterationMode == IterationMode.ITERATION_THROWS) {
                throw new IllegalStateException("simulated scanIteration failure");
            }
            List<String> keys = matching(pattern);
            FakeScanIteration iteration = switch (iterationMode) {
                case SINGLE_BATCH -> new FakeScanIteration(keys);
                case MULTI_BATCH -> new FakeScanIteration(splitBatches(keys), FakeScanIteration.Failure.NONE);
                case COMPLETED_ON_FIRST_CHECK -> new FakeScanIteration(List.of(), FakeScanIteration.Failure.NONE);
                case TRUNCATED_NULL_BATCH -> new FakeScanIteration(splitBatches(keys),
                        FakeScanIteration.Failure.NULL_BATCH);
                case TRUNCATED_THROW_BATCH -> new FakeScanIteration(splitBatches(keys),
                        FakeScanIteration.Failure.THROW_BATCH);
                case ITERATION_THROWS -> throw new IllegalStateException("unreachable");
            };
            lastIteration = iteration;
            return iteration;
        }

        private static List<List<String>> splitBatches(List<String> keys) {
            List<List<String>> batches = new ArrayList<>();
            for (int index = 0; index < keys.size(); index += BATCH_SIZE) {
                batches.add(new ArrayList<>(keys.subList(index, Math.min(keys.size(), index + BATCH_SIZE))));
            }
            return batches;
        }

        private List<String> matching(String pattern) {
            String prefix = pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern;
            List<String> matched = new ArrayList<>();
            for (String key : values.keySet()) {
                if (key.startsWith(prefix)) {
                    matched.add(key);
                }
            }
            Collections.sort(matched);
            return matched;
        }
    }

    /**
     * Fake Jedis {@code ScanIteration}. An empty batch list models an iteration that reports
     * completion on the very first check; a failure mode models a scan that terminates midway
     * (after the first batch) by returning null or throwing from {@code nextBatchList()}.
     */
    static final class FakeScanIteration {
        enum Failure {
            NONE,
            NULL_BATCH,
            THROW_BATCH
        }

        private final List<List<String>> batches;
        private final Failure failure;
        private int batchIndex;
        int nextBatchCalls;

        FakeScanIteration(List<String> keys) {
            this(List.of(keys), Failure.NONE);
        }

        FakeScanIteration(List<List<String>> batches, Failure failure) {
            this.batches = new ArrayList<>(batches);
            this.failure = failure;
        }

        public boolean isIterationCompleted() {
            return batchIndex >= batches.size();
        }

        public List<String> nextBatchList() {
            nextBatchCalls++;
            if (batchIndex >= batches.size()) {
                return null;
            }
            if (batchIndex == 1 && failure == Failure.NULL_BATCH) {
                return null;
            }
            if (batchIndex == 1 && failure == Failure.THROW_BATCH) {
                throw new IllegalStateException("simulated scan batch failure");
            }
            return batches.get(batchIndex++);
        }
    }

    static final class FakeRedisClusterClient extends FakeRedisClient {
    }

    static final class CloseableRedisClient extends FakeRedisClient implements AutoCloseable {
        private final AtomicInteger closeCount = new AtomicInteger();

        @Override
        public void close() {
            closeCount.incrementAndGet();
        }

        int closeCount() {
            return closeCount.get();
        }
    }

    static class ExplodingRedisClient extends FakeRedisClient {
        @Override
        public FakeRedisPipeline pipeline() {
            return new ExplodingPipeline(this);
        }
    }

    static class FakeRedisPipeline {
        protected final FakeRedisClient client;
        private final List<Runnable> operations = new ArrayList<>();

        FakeRedisPipeline(FakeRedisClient client) {
            this.client = client;
        }

        public FakeRedisPipeline expire(String key, int ttlSeconds) {
            operations.add(() -> client.expire(key, ttlSeconds));
            return this;
        }

        public List<Object> execute() {
            operations.forEach(Runnable::run);
            operations.clear();
            return List.of();
        }
    }

    static final class ExplodingPipeline extends FakeRedisPipeline {
        ExplodingPipeline(FakeRedisClient client) {
            super(client);
        }

        @Override
        public FakeRedisPipeline expire(String key, int ttlSeconds) {
            throw new IllegalStateException("boom");
        }
    }

    /**
     * Mimics Jedis: binary values are stored via {@code set(byte[], byte[])} and only
     * {@code get(byte[])} returns raw bytes; {@code get(String)} would UTF-8-decode.
     */
    static class JedisLikeBinaryClient {
        private final Map<String, byte[]> values = new ConcurrentHashMap<>();

        public String set(byte[] key, byte[] value) {
            values.put(new String(key, StandardCharsets.UTF_8), value);
            return "OK";
        }

        public byte[] get(byte[] key) {
            return values.get(new String(key, StandardCharsets.UTF_8));
        }

        public String get(String key) {
            byte[] value = values.get(key);
            if (value == null) {
                return null;
            }
            return new String(value, StandardCharsets.UTF_8);
        }
    }
}
