/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.logging.LoggerProtocol;
import com.openjiuwen.core.common.utils.IsolatedActions;
import com.openjiuwen.core.session.AgentSessionApi;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Per-session state of {@link AgentGuardRail}: script records, observed secrets and
 * runtime risk markers.
 *
 * <p>State is isolated by session id and kept in the session state map, so it lives
 * as long as the session does. The rail never writes state to a file. Mutations are
 * serialized per session because tool calls may run in parallel on the same session.</p>
 *
 * <p>When no session is available (for example a detached unit test) the state
 * degrades to one in-memory bucket, so detection still works.</p>
 *
 * @since 0.1.19
 */
final class AgentGuardState {
    private static final LoggerProtocol LOGGER = Loggers.COMMON;

    private static final String KEY_SCRIPT_ARTIFACTS = "agent_guard.script_artifacts";
    private static final String KEY_OBSERVED_SECRETS = "agent_guard.observed_secrets";
    private static final String KEY_RUNTIME_RISK = "agent_guard.runtime_risk";

    private static final String FIELD_HASH = "hash";
    private static final String FIELD_FLAGS = "flags";
    private static final String FIELD_TS = "ts";
    private static final String FIELD_VALUE = "value";
    private static final String FIELD_PATH = "path";

    private static final String FALLBACK_BUCKET = "";

    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> detachedState = new ConcurrentHashMap<>();

    /**
     * One script written by a write tool, keyed by its absolute path.
     *
     * @param path      absolute path
     * @param hash      first 16 hex characters of the content hash
     * @param riskFlags risk flags assessed at write time
     * @param timestamp write time in epoch seconds
     */
    record ScriptRecord(String path, String hash, List<String> riskFlags, double timestamp) {
    }

    /**
     * Records a script artifact, replacing any previous record of the same path.
     *
     * <p>An empty risk-flag list overwrites the previous record, which disables its
     * blocking effect (section 4.3.2 step 3).</p>
     *
     * @param session   current session, may be {@code null}
     * @param path      absolute script path
     * @param hash      content hash prefix, empty when the body was empty
     * @param riskFlags risk flags of the body
     */
    void noteScriptArtifact(AgentSessionApi session, String path, String hash, List<String> riskFlags) {
        if (path == null || path.isBlank()) {
            return;
        }
        withLock(session, () -> {
            // Records are kept as a list, never as a path-keyed map: the session state store
            // resolves dots as nested paths, so a key such as "cleanup.sh" would be split
            // into a nested "cleanup" -> "sh" entry and the record would be lost.
            List<Object> records = new ArrayList<>(readList(session, KEY_SCRIPT_ARTIFACTS));
            records.removeIf(item -> path.equals(fieldOf(item, FIELD_PATH)));
            Map<String, Object> record = new LinkedHashMap<>();
            record.put(FIELD_PATH, path);
            record.put(FIELD_HASH, hash == null ? "" : hash);
            record.put(FIELD_FLAGS, riskFlags == null ? List.of() : new ArrayList<>(riskFlags));
            record.put(FIELD_TS, epochSeconds());
            records.add(record);
            if (records.size() > AgentGuardRules.MAX_SCRIPT_RECORDS) {
                records = new ArrayList<>(records.subList(
                        records.size() - AgentGuardRules.MAX_SCRIPT_RECORDS, records.size()));
            }
            writeList(session, KEY_SCRIPT_ARTIFACTS, records);
        });
    }

    /**
     * Looks up a script record by absolute path.
     *
     * @param session current session, may be {@code null}
     * @param path    absolute script path
     * @return matching record, or {@code null} when the path was never written
     */
    ScriptRecord findScriptArtifact(AgentSessionApi session, String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        List<Object> records = readList(session, KEY_SCRIPT_ARTIFACTS);
        for (Object item : records) {
            if (path.equals(fieldOf(item, FIELD_PATH))) {
                return new ScriptRecord(path,
                        stringValue(fieldOf(item, FIELD_HASH)),
                        stringList(fieldOf(item, FIELD_FLAGS)),
                        numberValue(fieldOf(item, FIELD_TS)));
            }
        }
        return null;
    }

    /**
     * Records observed secret values, deduplicated by hash.
     *
     * <p>A repeated value does not refresh its timestamp, so the lifetime of a record
     * is measured from its first observation rather than being a sliding window.</p>
     *
     * @param session current session, may be {@code null}
     * @param values  secret values
     */
    void noteObservedSecrets(AgentSessionApi session, List<String> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        withLock(session, () -> {
            List<Object> entries = new ArrayList<>(readList(session, KEY_OBSERVED_SECRETS));
            double now = epochSeconds();
            entries.removeIf(item -> expired(item, now));
            LinkedHashSet<String> seen = new LinkedHashSet<>();
            for (Object item : entries) {
                if (item instanceof Map<?, ?> entry) {
                    seen.add(stringValue(entry.get(FIELD_HASH)));
                }
            }
            for (String value : values) {
                if (value == null || value.isBlank()) {
                    continue;
                }
                String hash = AgentGuardHashing.shortHash(value);
                if (!seen.add(hash)) {
                    continue;
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put(FIELD_HASH, hash);
                entry.put(FIELD_VALUE, value);
                entry.put(FIELD_TS, now);
                entries.add(entry);
            }
            if (entries.size() > AgentGuardRules.MAX_OBSERVED_SECRETS) {
                entries = new ArrayList<>(entries.subList(
                        entries.size() - AgentGuardRules.MAX_OBSERVED_SECRETS, entries.size()));
            }
            writeList(session, KEY_OBSERVED_SECRETS, entries);
        });
    }

    /**
     * Returns the observed secret values that are still within their lifetime.
     *
     * @param session current session, may be {@code null}
     * @return live secret values in observation order
     */
    List<String> getObservedSecrets(AgentSessionApi session) {
        List<Object> entries = readList(session, KEY_OBSERVED_SECRETS);
        if (entries.isEmpty()) {
            return List.of();
        }
        double now = epochSeconds();
        List<String> values = new ArrayList<>();
        for (Object item : entries) {
            if (expired(item, now) || !(item instanceof Map<?, ?> entry)) {
                continue;
            }
            String value = stringValue(entry.get(FIELD_VALUE));
            if (!value.isBlank()) {
                values.add(value);
            }
        }
        return values;
    }

    /**
     * Merges runtime risk markers into the session set.
     *
     * @param session current session, may be {@code null}
     * @param markers markers to add
     */
    void noteRuntimeRisk(AgentSessionApi session, List<String> markers) {
        if (markers == null || markers.isEmpty()) {
            return;
        }
        withLock(session, () -> {
            LinkedHashSet<String> merged = new LinkedHashSet<>(stringList(readValue(session, KEY_RUNTIME_RISK)));
            for (String marker : markers) {
                if (marker != null && !marker.isBlank()) {
                    merged.add(marker);
                }
            }
            writeValue(session, KEY_RUNTIME_RISK, new ArrayList<>(merged));
        });
    }

    /**
     * Returns the runtime risk markers of the session.
     *
     * @param session current session, may be {@code null}
     * @return marker list, empty when none were recorded
     */
    List<String> getRuntimeRisk(AgentSessionApi session) {
        return stringList(readValue(session, KEY_RUNTIME_RISK));
    }

    private void withLock(AgentSessionApi session, Runnable action) {
        ReentrantLock lock = lockFor(session);
        lock.lock();
        try {
            action.run();
        } finally {
            lock.unlock();
        }
    }

    private ReentrantLock lockFor(AgentSessionApi session) {
        return locks.computeIfAbsent(bucketKey(session), key -> new ReentrantLock());
    }

    private static String bucketKey(AgentSessionApi session) {
        String sessionId = session == null ? null : session.getSessionId();
        return sessionId == null || sessionId.isBlank() ? FALLBACK_BUCKET : sessionId;
    }

    private Object readValue(AgentSessionApi session, String key) {
        if (session == null) {
            return detachedState.getOrDefault(bucketKey(null), Map.of()).get(key);
        }
        IsolatedActions.IsolatedOutcome<Object> outcome = IsolatedActions.callIsolated(() -> session.getState(key));
        if (outcome.hasFailure()) {
            LOGGER.debug("[agent-guard] session state read failed: {}", outcome.failure().getMessage());
            return null;
        }
        return outcome.value();
    }

    private void writeValue(AgentSessionApi session, String key, Object value) {
        if (session == null) {
            detachedState.computeIfAbsent(bucketKey(null), bucket -> new ConcurrentHashMap<>()).put(key, value);
            return;
        }
        Optional<Throwable> failure = IsolatedActions.runIsolated(() -> session.updateState(Map.of(key, value)));
        failure.ifPresent(cause -> LOGGER.debug("[agent-guard] session state write failed: {}",
                cause.getMessage()));
    }

    private List<Object> readList(AgentSessionApi session, String key) {
        Object raw = readValue(session, key);
        if (raw instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        return new ArrayList<>();
    }

    private void writeList(AgentSessionApi session, String key, List<Object> value) {
        writeValue(session, key, new ArrayList<>(value));
    }

    private static Object fieldOf(Object item, String field) {
        return item instanceof Map<?, ?> map ? map.get(field) : null;
    }

    private static boolean expired(Object item, double now) {
        if (!(item instanceof Map<?, ?> entry)) {
            return true;
        }
        return now - numberValue(entry.get(FIELD_TS)) > AgentGuardRules.OBSERVED_SECRET_TTL_SECONDS;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static double numberValue(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0.0D;
    }

    private static List<String> stringList(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    result.add(String.valueOf(item));
                }
            }
        }
        return result;
    }

    private static double epochSeconds() {
        return System.currentTimeMillis() / 1000.0D;
    }
}
