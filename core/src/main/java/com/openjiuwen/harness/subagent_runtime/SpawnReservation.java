/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.harness.subagent_runtime.model.SubagentMetadata;

/**
 * Placeholder for one pending subagent instance creation.
 *
 * <p>Mirrors {@code SpawnReservation} in
 * {@code openjiuwen/harness/subagent_runtime/registry.py}. Both {@link #commit} and
 * {@link #rollback} are idempotent, and {@link #close()} rolls back when the reservation was never
 * committed so the two-phase quota stays balanced under try-with-resources.</p>
 *
 * @since 0.1.19
 */
public final class SpawnReservation implements AutoCloseable {

    private final SubagentRegistry registry;
    private volatile boolean active = true;

    SpawnReservation(SubagentRegistry registry) {
        this.registry = registry;
    }

    /**
     * Converts the placeholder into a registered live slot.
     *
     * @param metadata metadata of the created instance, may be {@code null}
     */
    public synchronized void commit(SubagentMetadata metadata) {
        if (!active) {
            return;
        }
        registry.register(metadata);
        registry.releasePending();
        active = false;
    }

    /**
     * Gives the placeholder slot back without registering anything.
     */
    public synchronized void rollback() {
        if (!active) {
            return;
        }
        registry.releasePending();
        active = false;
    }

    /**
     * Reports whether this reservation still holds an uncommitted slot.
     *
     * @return {@code true} until {@link #commit} or {@link #rollback} runs
     */
    public boolean isActive() {
        return active;
    }

    /**
     * Rolls back when the reservation was never committed.
     */
    @Override
    public void close() {
        rollback();
    }
}
