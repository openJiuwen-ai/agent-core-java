/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.harness.subagent_runtime.model.SubagentMetadata;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the two-phase quota ledger, the idempotency of {@link SpawnReservation} and the ordering
 * guarantees used by LRU eviction and diagnostics.
 */
class SubagentRegistryTest {

    private static final long AWAIT_MILLIS = 10_000L;
    private static final String CAPACITY_CODE = "DEEPAGENT_SUBAGENT_CAPACITY_INVALID";

    private static SubagentRegistry registry(int maxSubagents) {
        return new SubagentRegistry(SubagentRuntimeConfig.builder().maxSubagents(maxSubagents).build());
    }

    private static SubagentMetadata metadata(String subagentId, long createdAtNanos, long lastUsedAtNanos) {
        return new SubagentMetadata(subagentId, "code_agent", "Coder", "writes code", "parent1",
                createdAtNanos, lastUsedAtNanos, null, "task", 1_000L, 1_000L);
    }

    /**
     * Registers a metadata entry through the public two-phase path so the ledger stays balanced.
     */
    private static void register(SubagentRegistry registry, SubagentMetadata metadata) {
        registry.reserveSlot().commit(metadata);
    }

    @Test
    void defaultsToTenSubagents() {
        assertEquals(10, SubagentRuntimeConfig.defaults().maxSubagents());
        assertEquals(10, new SubagentRegistry(null).snapshot().get("max").intValue());
    }

    @Test
    void reserveSlotCountsTowardTheQuotaBeforeCommit() {
        SubagentRegistry registry = registry(2);

        SpawnReservation first = registry.reserveSlot();
        assertEquals(1, registry.count());
        registry.reserveSlot();
        assertEquals(2, registry.count());

        BaseError error = assertThrows(BaseError.class, registry::reserveSlot);
        assertEquals(CAPACITY_CODE, error.getStatus().name());

        first.rollback();
        assertEquals(1, registry.count());
    }

    @Test
    void commitReplacesThePendingSlotWithTheLiveEntry() {
        SubagentRegistry registry = registry(2);

        SpawnReservation reservation = registry.reserveSlot();
        assertEquals(1, registry.count());
        assertNull(registry.findMetadata("sub1"));

        reservation.commit(metadata("sub1", 1L, 1L));

        assertEquals(1, registry.count());
        assertEquals(0, registry.snapshot().get("pending").intValue());
        assertNotNull(registry.findMetadata("sub1"));
        assertFalse(reservation.isActive());
    }

    @Test
    void commitAndRollbackAreIdempotent() {
        SubagentRegistry registry = registry(4);

        SpawnReservation committed = registry.reserveSlot();
        committed.commit(metadata("sub1", 1L, 1L));
        committed.commit(metadata("sub2", 2L, 2L));
        committed.rollback();
        committed.close();

        assertEquals(1, registry.count());
        assertNotNull(registry.findMetadata("sub1"));
        assertNull(registry.findMetadata("sub2"));

        SpawnReservation rolledBack = registry.reserveSlot();
        rolledBack.rollback();
        rolledBack.rollback();
        rolledBack.commit(metadata("sub3", 3L, 3L));
        rolledBack.close();

        // A rollback is final: a later commit cannot resurrect the reservation.
        assertEquals(1, registry.count());
        assertNull(registry.findMetadata("sub3"));
    }

    @Test
    void closeRollsBackAnUncommittedReservation() {
        SubagentRegistry registry = registry(1);

        try (SpawnReservation reservation = registry.reserveSlot()) {
            assertEquals(1, registry.count());
            assertTrue(reservation.isActive());
        }

        assertEquals(0, registry.count());
        assertEquals(0, registry.snapshot().get("pending").intValue());
    }

    @Test
    void concurrentReservationsNeverOvershootTheQuota() throws Exception {
        SubagentRegistry registry = registry(10);
        int threads = 12;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger granted = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        for (int index = 0; index < threads; index++) {
            int slot = index;
            Thread thread = new Thread(() -> {
                try {
                    start.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
                    SpawnReservation reservation = registry.reserveSlot();
                    reservation.commit(metadata("sub" + slot, slot, slot));
                    granted.incrementAndGet();
                } catch (BaseError e) {
                    rejected.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        start.countDown();
        assertTrue(done.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS), "worker threads did not finish");

        assertEquals(10, granted.get());
        assertEquals(2, rejected.get());
        assertEquals(10, registry.count());
        assertEquals(10, registry.listLive().size());
        assertEquals(0, registry.snapshot().get("pending").intValue());
        assertEquals(10, registry.snapshot().get("used").intValue());
    }

    @Test
    void lruCandidatesAreOrderedByLastUseAndMoveOnTouch() {
        SubagentRegistry registry = registry(4);
        register(registry, metadata("first", 10L, 100L));
        register(registry, metadata("second", 20L, 200L));
        register(registry, metadata("third", 30L, 300L));

        assertEquals(List.of("first", "second", "third"), registry.lruCandidates());

        registry.touch("first");

        List<String> afterTouch = registry.lruCandidates();
        assertEquals(3, afterTouch.size());
        assertEquals("second", afterTouch.get(0));
        assertEquals("third", afterTouch.get(1));
        assertEquals("first", afterTouch.get(2));
    }

    @Test
    void touchOnUnknownInstanceIsIgnored() {
        SubagentRegistry registry = registry(2);

        registry.touch("missing");
        registry.touch(null);

        assertTrue(registry.lruCandidates().isEmpty());
    }

    @Test
    void listLiveIsOrderedByCreationTime() {
        SubagentRegistry registry = registry(4);
        register(registry, metadata("late", 30L, 1L));
        register(registry, metadata("early", 10L, 1L));
        register(registry, metadata("middle", 20L, 1L));

        List<SubagentMetadata> live = registry.listLive();

        assertEquals(List.of("early", "middle", "late"), live.stream().map(SubagentMetadata::getSubagentId).toList());
    }

    @Test
    void releaseFreesTheSlotForANewReservation() {
        SubagentRegistry registry = registry(1);
        register(registry, metadata("sub1", 1L, 1L));

        assertThrows(BaseError.class, registry::reserveSlot);

        registry.release("sub1");
        assertEquals(0, registry.count());
        assertNull(registry.findMetadata("sub1"));

        SpawnReservation again = registry.reserveSlot();
        assertTrue(again.isActive());
        again.rollback();
    }

    @Test
    void registerIgnoresNullAndReleaseIgnoresUnknown() {
        SubagentRegistry registry = registry(2);

        registry.register(null);
        registry.release("missing");
        registry.release(null);

        assertEquals(0, registry.count());
    }

    @Test
    void snapshotReportsUsedPendingAndMax() {
        SubagentRegistry registry = registry(3);
        register(registry, metadata("sub1", 1L, 1L));
        registry.reserveSlot();

        Map<String, Integer> snapshot = registry.snapshot();

        assertEquals(3, snapshot.size());
        assertEquals(2, snapshot.get("used"));
        assertEquals(1, snapshot.get("pending"));
        assertEquals(3, snapshot.get("max"));
    }
}
