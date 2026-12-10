/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Mirrors Python's {@code AbstractSandboxStore} in
 * {@code openjiuwen/core/sys_operation/sandbox/gateway/sandbox_store.py}.
 *
 * <p>Stores that deserialize records must round-trip their metadata. The gateway uses
 * a private metadata token to distinguish a restored record from a new generation.
 */
public abstract class AbstractSandboxStore {

    private static final String RECORD_GENERATION = "_ojw_sandbox_record_generation";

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
     * <p>The default implementation conservatively returns an empty list without invoking
     * {@code mayEvict}. Implementations without atomic predicate support therefore skip guarded
     * TTL eviction instead of performing unguarded eviction.</p>
     *
     * @param idleTtlSeconds idle TTL in seconds
     * @param now current epoch seconds
     * @param mayEvict predicate invoked under the store lock; {@code false} skips the key
     * @return records actually removed
     */
    public List<SandboxRecord> evictExpired(int idleTtlSeconds, double now, Predicate<String> mayEvict) {
        return List.of();
    }

    /**
     * Identifies a record across store reads. A store returning deserialized copies preserves
     * the private generation token with the record's metadata; a newly created generation must
     * not inherit that token. The in-memory store uses the record object itself.
     *
     * @param record record whose generation witness is read
     * @return the stored generation witness, or empty when the record has none
     */
    Optional<Object> generationIdentity(SandboxRecord record) {
        Object token = record.getMetadata().get(RECORD_GENERATION);
        return token instanceof String value && !value.isBlank()
                ? Optional.of(value)
                : Optional.empty();
    }

    /**
     * Captures the record's generation, stamping it before its next write if needed.
     *
     * @param record record whose generation must be captured
     * @return the generation witness, minted and stored on the record when absent
     */
    final Object captureGeneration(SandboxRecord record) {
        Optional<Object> identity = generationIdentity(record);
        if (identity.isPresent()) {
            return identity.get();
        }
        String token = UUID.randomUUID().toString();
        record.getMetadata().put(RECORD_GENERATION, token);
        return token;
    }

    /**
     * Starts a new generation on an unpublished copy-on-write record.
     *
     * <p>A copying store preserves the private generation token together with the record's
     * metadata, so a copy of a previously published record would otherwise keep the old
     * generation's witness. Removing that token before capturing a fresh one makes the copy a
     * new generation: receipts and capabilities bound to the copied-from generation no longer
     * match it. Call this only on a copy that is about to be published as a new incarnation,
     * never on a resident record and never on a no-op synchronization of one.</p>
     *
     * @param record unpublished record whose generation must be renewed
     * @return the new generation witness, minted after dropping any inherited token
     */
    final Object renewGeneration(SandboxRecord record) {
        record.getMetadata().remove(RECORD_GENERATION);
        return captureGeneration(record);
    }

    /**
     * Captures and, for a legacy resident record, persists its generation under the store lock.
     *
     * @param key store key that owns the record
     * @param record resident record whose generation must be captured
     * @return the generation witness, persisting a minted token when absent
     */
    final Object captureStoredGeneration(String key, SandboxRecord record) {
        Optional<Object> identity = generationIdentity(record);
        if (identity.isPresent()) {
            return identity.get();
        }
        Object token = captureGeneration(record);
        set(key, record);
        return token;
    }

    final boolean matchesGeneration(Object witness, SandboxRecord record) {
        return witness != null && record != null
                && generationIdentity(record).map(witness::equals).orElse(false);
    }
}
