/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.session.stream.TraceSchema;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Read-only views over streamed chunks.
 *
 * <p>Mirrors {@code _parse_chunk}, {@code _pick_str} and {@code _truncate} in
 * {@code openjiuwen/harness/subagent_runtime/activity.py}. Projectors run on the turn thread for
 * every chunk, so the helpers accept any shape the two producers emit (an {@link TraceSchema}
 * subclass or a plain map) and never throw on unexpected payload types.</p>
 *
 * @since 0.1.19
 */
public final class ChunkViews {

    private static final String KEY_TYPE = "type";
    private static final String KEY_PAYLOAD = "payload";
    private static final String ELLIPSIS = "...";

    private ChunkViews() {
    }

    /**
     * Reads the chunk type.
     *
     * @param chunk streamed chunk, may be {@code null}
     * @return chunk type, or {@code null} when the chunk carries none
     */
    public static String typeOf(Object chunk) {
        if (chunk == null) {
            return null;
        }
        if (chunk instanceof TraceSchema schema) {
            return schema.getType();
        }
        if (chunk instanceof Map<?, ?> map) {
            Object value = map.get(KEY_TYPE);
            return value == null ? null : String.valueOf(value);
        }
        return null;
    }

    /**
     * Reads the chunk payload as a map.
     *
     * @param chunk streamed chunk, may be {@code null}
     * @return payload map, or an empty map when the payload is absent or not a map
     */
    public static Map<String, Object> payloadOf(Object chunk) {
        Object raw = rawPayload(chunk);
        if (!(raw instanceof Map<?, ?> map)) {
            return Collections.emptyMap();
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            payload.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return payload;
    }

    /**
     * Returns the payload of a chunk without requiring it to be a map.
     *
     * @param chunk streamed chunk, may be {@code null}
     * @return raw payload, or {@code null} when absent
     */
    public static Object rawPayload(Object chunk) {
        if (chunk == null) {
            return null;
        }
        if (chunk instanceof TraceSchema schema) {
            return schema.getPayload();
        }
        if (chunk instanceof Map<?, ?> map) {
            return map.get(KEY_PAYLOAD);
        }
        return null;
    }

    /**
     * Picks the first key holding a non-blank string value.
     *
     * @param payload payload map, may be {@code null}
     * @param keys candidate keys in priority order
     * @return trimmed value, or {@code null} when no key holds one
     */
    public static String pickStr(Map<String, Object> payload, String... keys) {
        if (payload == null || keys == null) {
            return null;
        }
        for (String key : keys) {
            Object value = payload.get(key);
            if (value == null) {
                continue;
            }
            String text = String.valueOf(value).strip();
            if (!text.isEmpty()) {
                return text;
            }
        }
        return null;
    }

    /**
     * Truncates text to at most {@code maxLen} characters.
     *
     * @param text text to truncate, may be {@code null}
     * @param maxLen maximum length, must not be negative
     * @return original text when it fits, otherwise a prefix ending with {@code ...}
     */
    public static String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxLen) {
            return text;
        }
        if (maxLen <= ELLIPSIS.length()) {
            return text.substring(0, Math.max(0, maxLen));
        }
        return text.substring(0, maxLen - ELLIPSIS.length()) + ELLIPSIS;
    }
}
