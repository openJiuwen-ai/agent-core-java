/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Mirrors Python's {@code AbstractSandboxStore} in
 * {@code openjiuwen/core/sys_operation/sandbox/gateway/sandbox_store.py}.
 */
public abstract class AbstractSandboxStore {

    public abstract Optional<SandboxRecord> get(String key);

    public abstract void set(String key, SandboxRecord record);

    public abstract Optional<SandboxRecord> hdel(String key);

    public abstract List<SandboxRecord> flushdb();

    /**
     * Removes records whose idle TTL expired.
     *
     * @param idleTtlSeconds idle TTL in seconds
     * @param now current epoch seconds
     * @return removed records
     */
    public abstract List<SandboxRecord> evictExpired(int idleTtlSeconds, double now);

    /**
     * Removes records whose idle TTL expired, asking {@code mayEvict} before each removal.
     *
     * <p>{@code mayEvict} runs under the store lock immediately before the key is removed, so a
     * gateway can atomically register pending-release bookkeeping and skip keys that already have
     * an in-flight release. Returning {@code false} keeps the record for a later sweep.</p>
     *
     * @param idleTtlSeconds idle TTL in seconds
     * @param now current epoch seconds
     * @param mayEvict predicate invoked under the store lock; {@code false} skips the key
     * @return records actually removed
     */
    public abstract List<SandboxRecord> evictExpired(int idleTtlSeconds, double now, Predicate<String> mayEvict);
}
