/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Shared helpers for hand-written tool schemas.
 *
 * <p>Tool arguments arrive as untyped maps. These helpers validate them once, at
 * the tool boundary, so business code never casts maps itself.</p>
 *
 * @since 0.1.17
 */
public final class ToolSchemas {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolSchemas() {
    }

    /**
     * Build an object schema.
     *
     * @param properties property schemas
     * @param required required property names
     * @return schema map
     */
    public static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        return schema;
    }

    /**
     * Build one property schema.
     *
     * @param type JSON type
     * @param description description
     * @return property schema
     */
    public static Map<String, Object> field(String type, String description) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("type", type);
        field.put("description", description);
        return field;
    }

    /**
     * Build a string-array property schema.
     *
     * @param description description
     * @return property schema
     */
    public static Map<String, Object> arrayField(String description) {
        Map<String, Object> field = field("array", description);
        field.put("items", Map.of("type", "string"));
        return field;
    }

    /**
     * Read a required non-blank string.
     *
     * @param inputs arguments
     * @param key property name
     * @return trimmed value
     */
    public static String requireText(Map<String, Object> inputs, String key) {
        Object value = inputs.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            throw new IllegalArgumentException(key + " must not be blank");
        }
        return String.valueOf(value).strip();
    }

    /**
     * Read an optional non-blank string.
     *
     * @param inputs arguments
     * @param key property name
     * @return trimmed value, or empty when the key is absent or blank
     */
    public static Optional<String> optionalText(Map<String, Object> inputs, String key) {
        Object value = inputs.get(key);
        return value == null || String.valueOf(value).isBlank()
                ? Optional.empty() : Optional.of(String.valueOf(value).strip());
    }

    /**
     * Read a string array; non-arrays become an empty list.
     *
     * @param value raw value
     * @return string list
     */
    public static List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            out.add(String.valueOf(item));
        }
        return out;
    }

    /**
     * Read a string list from a single path string, a JSON-encoded array string,
     * or an actual list. Mirrors the {@code abs_file_path_list} schema contract
     * where a tool declares the field as a string that may hold one path or a
     * JSON array of paths.
     *
     * @param value raw value (string, JSON array string, or list)
     * @return parsed string list, possibly empty when the input is blank or
     *         holds a malformed JSON array
     */
    public static List<String> stringList(Object value) {
        Object parsed = value;
        if (parsed instanceof String text) {
            String trimmed = text.strip();
            if (trimmed.startsWith("[")) {
                try {
                    parsed = MAPPER.readValue(trimmed, List.class);
                } catch (IOException error) {
                    return List.of();
                }
            } else {
                return trimmed.isEmpty() ? List.of() : List.of(trimmed);
            }
        }
        return strings(parsed);
    }

    /**
     * Read a number with a fallback.
     *
     * @param value raw value
     * @param fallback value used when absent or unparseable
     * @return number
     */
    public static long number(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text) {
            try {
                return Long.parseLong(text.strip());
            } catch (NumberFormatException error) {
                return fallback;
            }
        }
        return fallback;
    }

    /**
     * Read a double with a fallback.
     *
     * @param value raw value
     * @param fallback value used when absent or unparseable
     * @return number
     */
    public static double decimal(Object value, double fallback) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String text) {
            try {
                return Double.parseDouble(text.strip());
            } catch (NumberFormatException error) {
                return fallback;
            }
        }
        return fallback;
    }
}
