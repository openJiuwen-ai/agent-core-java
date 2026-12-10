/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Mirrors Python's {@code InMemorySandboxStore} in
 * {@code openjiuwen/core/sys_operation/sandbox/gateway/sandbox_store.py}.
 */
public final class InMemorySandboxStore extends AbstractSandboxStore {

    private final Map<String, SandboxRecord> records = new LinkedHashMap<>();

    @Override
    Optional<Object> generationIdentity(SandboxRecord record) {
        // Replacing an entry with a byte-for-byte equivalent new object is still a new generation.
        return Optional.of(record);
    }

    @Override
    public synchronized Optional<SandboxRecord> get(String key) {
        return Optional.ofNullable(records.get(key));
    }

    @Override
    public synchronized void set(String key, SandboxRecord record) {
        records.put(key, record);
    }

    @Override
    public synchronized Optional<SandboxRecord> hdel(String key) {
        return Optional.ofNullable(records.remove(key));
    }

    @Override
    public synchronized List<SandboxRecord> flushdb() {
        List<SandboxRecord> snapshot = new ArrayList<>(records.values());
        records.clear();
        return snapshot;
    }

    @Override
    public synchronized List<SandboxRecord> evictExpired(int idleTtlSeconds, double now) {
        return evictExpired(idleTtlSeconds, now, key -> true);
    }

    @Override
    public synchronized List<SandboxRecord> evictExpired(
            int idleTtlSeconds, double now, Predicate<String> mayEvict) {
        Objects.requireNonNull(mayEvict, "mayEvict");
        List<String> expiredKeys = new ArrayList<>();
        for (Map.Entry<String, SandboxRecord> entry : records.entrySet()) {
            if ((now - entry.getValue().getLastUsedTs()) > idleTtlSeconds) {
                expiredKeys.add(entry.getKey());
            }
        }

        List<SandboxRecord> expiredRecords = new ArrayList<>(expiredKeys.size());
        for (String key : expiredKeys) {
            if (!mayEvict.test(key)) {
                continue;
            }
            SandboxRecord removed = records.remove(key);
            if (removed != null) {
                expiredRecords.add(removed);
            }
        }
        return expiredRecords;
    }
}
