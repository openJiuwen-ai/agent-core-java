/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.session.AgentSessionApi;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parent-session checkpoint namespace for subagent records and turn history.
 *
 * <p>Mirrors {@code openjiuwen/harness/subagent_runtime/persistence.py}. The bucket has the shape
 * {@code {records: {}, turns: {}, activities: {}, revision: 0}} and lives under
 * {@link #SUBAGENTS_KEY} in the parent session state.</p>
 *
 * @since 0.1.19
 */
public final class SubagentPersistence {

    /** Session-state key holding the whole subagent namespace. */
    public static final String SUBAGENTS_KEY = "subagents";

    /** Default page size of a snapshot request. */
    public static final int DEFAULT_SNAPSHOT_PAGE_SIZE = 20;

    /** Maximum number of turns kept per instance. */
    public static final int MAX_TURNS_PER_INSTANCE = 50;

    /** Maximum number of persistable activities kept per instance. */
    public static final int MAX_ACTIVITIES_PER_INSTANCE = 50;

    private static final String KEY_RECORDS = "records";
    private static final String KEY_TURNS = "turns";
    private static final String KEY_ACTIVITIES = "activities";
    private static final String KEY_REVISION = "revision";
    private static final String FIELD_CLOSED_AT_MS = "closed_at_ms";
    private static final String FIELD_UPDATED_AT_MS = "updated_at_ms";
    private static final String FIELD_CREATED_AT_MS = "created_at_ms";

    private SubagentPersistence() {
    }

    /**
     * Returns an empty bucket.
     *
     * @return mutable empty bucket
     */
    public static Map<String, Object> emptyBucket() {
        Map<String, Object> bucket = new LinkedHashMap<>();
        bucket.put(KEY_RECORDS, new LinkedHashMap<String, Object>());
        bucket.put(KEY_TURNS, new LinkedHashMap<String, Object>());
        bucket.put(KEY_ACTIVITIES, new LinkedHashMap<String, Object>());
        bucket.put(KEY_REVISION, 0);
        return bucket;
    }

    /**
     * Reads the bucket from the parent session state.
     *
     * @param session parent product session, may be {@code null}
     * @return normalized bucket, an empty bucket when absent or mistyped
     */
    public static Map<String, Object> readBucket(AgentSessionApi session) {
        if (session == null) {
            return emptyBucket();
        }
        Object raw = session.getState(SUBAGENTS_KEY);
        if (!(raw instanceof Map<?, ?> rawMap)) {
            return emptyBucket();
        }
        Map<String, Object> bucket = new LinkedHashMap<>();
        bucket.put(KEY_RECORDS, mapSection(rawMap.get(KEY_RECORDS)));
        bucket.put(KEY_TURNS, mapSection(rawMap.get(KEY_TURNS)));
        bucket.put(KEY_ACTIVITIES, mapSection(rawMap.get(KEY_ACTIVITIES)));
        bucket.put(KEY_REVISION, intValue(rawMap.get(KEY_REVISION)));
        return bucket;
    }

    /**
     * Merges a partial bucket into the subagents namespace.
     *
     * <p>{@code records}/{@code turns}/{@code activities} are shallow-merged per key; every other
     * key overwrites.</p>
     *
     * @param session parent product session, ignored when {@code null}
     * @param partial values to merge
     */
    public static void mergeBucket(AgentSessionApi session, Map<String, Object> partial) {
        if (session == null || partial == null) {
            return;
        }
        Map<String, Object> bucket = readBucket(session);
        for (Map.Entry<String, Object> entry : partial.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if ((KEY_RECORDS.equals(key) || KEY_TURNS.equals(key) || KEY_ACTIVITIES.equals(key))
                    && value instanceof Map<?, ?> section) {
                Map<String, Object> merged = mapSection(bucket.get(key));
                merged.putAll(mapSection(section));
                bucket.put(key, merged);
                continue;
            }
            bucket.put(key, value);
        }
        session.updateState(Map.of(SUBAGENTS_KEY, bucket));
    }

    /**
     * Upper bound on persisted subagent records for one parent session.
     *
     * @param maxSubagents configured quota
     * @return {@code max(maxSubagents * 4, 40)}
     */
    public static int maxPersistedRecords(int maxSubagents) {
        return Math.max(maxSubagents * 4, 40);
    }

    /**
     * Applies per-instance turn/activity limits and FIFO record trimming.
     *
     * @param records record map keyed by subagent id
     * @param turns turn map keyed by subagent id
     * @param maxRecords maximum number of records to keep
     * @param activities activity map keyed by subagent id
     * @return trimmed sections
     */
    public static Trimmed trimBucket(Map<String, Object> records, Map<String, Object> turns,
            int maxRecords, Map<String, Object> activities) {
        Map<String, Object> trimmedRecords = mapSection(records);
        Map<String, Object> trimmedTurns = listSection(turns);
        Map<String, Object> trimmedActivities = listSection(activities);

        for (Map.Entry<String, Object> entry : new ArrayList<>(trimmedTurns.entrySet())) {
            if (entry.getValue() instanceof List<?> items) {
                trimmedTurns.put(entry.getKey(), tail(items, MAX_TURNS_PER_INSTANCE));
            }
        }
        for (Map.Entry<String, Object> entry : new ArrayList<>(trimmedActivities.entrySet())) {
            if (entry.getValue() instanceof List<?> items) {
                trimmedActivities.put(entry.getKey(), tail(items, MAX_ACTIVITIES_PER_INSTANCE));
            }
        }
        if (trimmedRecords.size() <= maxRecords) {
            return new Trimmed(trimmedRecords, trimmedTurns, trimmedActivities);
        }
        List<Map.Entry<String, Object>> sorted = new ArrayList<>(trimmedRecords.entrySet());
        sorted.sort(Comparator.comparingDouble(entry -> recordSortKey(entry.getValue())));
        int excess = sorted.size() - maxRecords;
        for (int index = 0; index < excess; index++) {
            String subagentId = sorted.get(index).getKey();
            trimmedRecords.remove(subagentId);
            trimmedTurns.remove(subagentId);
            trimmedActivities.remove(subagentId);
        }
        return new Trimmed(trimmedRecords, trimmedTurns, trimmedActivities);
    }

    /**
     * Sort key of a record: {@code closed_at_ms} then {@code updated_at_ms} then
     * {@code created_at_ms}, defaulting to {@code 0}.
     *
     * @param raw record map
     * @return sort key
     */
    public static double recordSortKey(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return 0.0;
        }
        for (String field : new String[] {FIELD_CLOSED_AT_MS, FIELD_UPDATED_AT_MS, FIELD_CREATED_AT_MS}) {
            Object value = map.get(field);
            if (value instanceof Number number) {
                return number.doubleValue();
            }
        }
        return 0.0;
    }

    /**
     * Trimmed bucket sections produced by {@link #trimBucket}.
     *
     * @param records record section
     * @param turns turn section
     * @param activities activity section
     */
    public record Trimmed(Map<String, Object> records, Map<String, Object> turns,
            Map<String, Object> activities) {
    }

    private static List<Object> tail(List<?> items, int limit) {
        List<Object> copy = new ArrayList<>(items);
        if (copy.size() <= limit) {
            return copy;
        }
        return new ArrayList<>(copy.subList(copy.size() - limit, copy.size()));
    }

    private static Map<String, Object> mapSection(Object raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private static Map<String, Object> listSection(Object raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object value = entry.getValue();
                if (value instanceof List<?> items) {
                    result.put(String.valueOf(entry.getKey()), new ArrayList<>(items));
                }
            }
        }
        return result;
    }

    private static int intValue(Object raw) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.strip());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }
}
