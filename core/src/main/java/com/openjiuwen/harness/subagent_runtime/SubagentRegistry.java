/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.harness.subagent_runtime.model.SubagentMetadata;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Synchronous quota ledger and metadata index for live subagent instances.
 *
 * <p>Mirrors {@code SubagentRegistry} in
 * {@code openjiuwen/harness/subagent_runtime/registry.py}. The account includes reserved but not
 * yet committed slots, so concurrent reservations can never overshoot {@code maxSubagents}.</p>
 *
 * <p>Every method is {@code synchronized} on this object and performs memory work only; callers
 * must not invoke control-layer methods while holding this lock (lock order is
 * {@code Control -> Registry -> Instance}).</p>
 *
 * @since 0.1.19
 */
public final class SubagentRegistry {

    private final SubagentRuntimeConfig config;
    private final Map<String, SubagentMetadata> table = new LinkedHashMap<>();
    private int pending;

    /**
     * Creates a registry bound to the given configuration.
     *
     * @param config runtime configuration providing {@code maxSubagents}
     */
    public SubagentRegistry(SubagentRuntimeConfig config) {
        this.config = config == null ? SubagentRuntimeConfig.defaults() : config;
    }

    /**
     * Returns the number of occupied slots, including reservations not yet committed.
     *
     * @return {@code table.size() + pending}
     */
    public synchronized int count() {
        return table.size() + pending;
    }

    /**
     * Reserves one slot for an instance about to be created.
     *
     * @return reservation that must be committed or rolled back
     * @throws com.openjiuwen.core.common.exception.BaseError with
     *         {@code DEEPAGENT_SUBAGENT_CAPACITY_INVALID} when the quota is exhausted
     */
    public synchronized SpawnReservation reserveSlot() {
        int limit = config.maxSubagents();
        int used = count();
        if (used >= limit) {
            throw SubagentErrors.capacityExceeded(used, limit);
        }
        pending = pending + 1;
        return new SpawnReservation(this);
    }

    /**
     * Registers live metadata for a committed instance.
     *
     * @param metadata metadata of the created instance
     */
    public synchronized void register(SubagentMetadata metadata) {
        if (metadata == null) {
            return;
        }
        table.put(metadata.getSubagentId(), metadata);
    }

    /**
     * Releases the slot held by an instance that left the live set.
     *
     * @param subagentId instance id, ignored when unknown
     */
    public synchronized void release(String subagentId) {
        if (subagentId == null) {
            return;
        }
        table.remove(subagentId);
    }

    /**
     * Stamps the last-use time of an instance, which drives LRU eviction order.
     *
     * @param subagentId instance id, ignored when unknown
     */
    public synchronized void touch(String subagentId) {
        SubagentMetadata metadata = subagentId == null ? null : table.get(subagentId);
        if (metadata == null) {
            return;
        }
        metadata.setLastUsedAtNanos(System.nanoTime());
    }

    /**
     * Looks up live metadata.
     *
     * @param subagentId instance id, may be {@code null}
     * @return live metadata, or {@code null} when the id is not registered
     */
    public synchronized SubagentMetadata findMetadata(String subagentId) {
        return subagentId == null ? null : table.get(subagentId);
    }

    /**
     * Lists live metadata ordered by creation time.
     *
     * @return metadata snapshot in ascending {@code createdAtNanos} order
     */
    public synchronized List<SubagentMetadata> listLive() {
        List<SubagentMetadata> live = new ArrayList<>(table.values());
        live.sort(Comparator.comparingLong(SubagentMetadata::getCreatedAtNanos));
        return live;
    }

    /**
     * Lists eviction candidates ordered by last use.
     *
     * <p>Only orders by {@code lastUsedAtNanos}; whether a candidate may actually be evicted is
     * decided by {@code SubagentInstance.isEvictable()} because that requires live runtime state.</p>
     *
     * @return instance ids in ascending {@code lastUsedAtNanos} order
     */
    public synchronized List<String> lruCandidates() {
        List<SubagentMetadata> ordered = new ArrayList<>(table.values());
        ordered.sort(Comparator.comparingLong(SubagentMetadata::getLastUsedAtNanos));
        List<String> ids = new ArrayList<>(ordered.size());
        for (SubagentMetadata metadata : ordered) {
            ids.add(metadata.getSubagentId());
        }
        return ids;
    }

    /**
     * Releases one uncommitted reservation.
     *
     * <p>Called by {@link SpawnReservation} only.</p>
     */
    synchronized void releasePending() {
        if (pending > 0) {
            pending = pending - 1;
        }
    }

    /**
     * Returns an immutable view of the current quota state, for tests and diagnostics.
     *
     * @return map with {@code used}, {@code pending} and {@code max}
     */
    public synchronized Map<String, Integer> snapshot() {
        Map<String, Integer> state = new LinkedHashMap<>();
        state.put("used", table.size() + pending);
        state.put("pending", pending);
        state.put("max", config.maxSubagents());
        return java.util.Collections.unmodifiableMap(state);
    }
}
