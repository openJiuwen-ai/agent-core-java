/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * JSON, hashing and text helpers shared by the skill authorization primitives.
 *
 * <p>The helpers keep the byte-level conventions of the Python module ({@code openjiuwen.harness.security.
 * skill_authorization}): a permission hash is the SHA-256 of a canonical JSON document whose keys are sorted and
 * whose non-ASCII characters are escaped, so a manifest produces the same digest in both runtimes.</p>
 */
final class SkillJson {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<Map<String, Object>>() { };

    /**
     * Sorts strings by code point, the order Python uses for {@code sort_keys=True}.
     */
    private static final Comparator<String> CODE_POINT_ORDER = (left, right) -> {
        int[] leftPoints = left.codePoints().toArray();
        int[] rightPoints = right.codePoints().toArray();
        int shared = Math.min(leftPoints.length, rightPoints.length);
        for (int index = 0; index < shared; index++) {
            int compared = Integer.compare(leftPoints[index], rightPoints[index]);
            if (compared != 0) {
                return compared;
            }
        }
        return Integer.compare(leftPoints.length, rightPoints.length);
    };

    private SkillJson() {
    }

    static Map<String, Object> parseObject(String json) throws IOException {
        return MAPPER.readValue(json, OBJECT);
    }

    /**
     * Returns a mutable copy in which every nested map and list is copied as well.
     *
     * @param value value to process
     * @return a deep copy of the value
     */
    @SuppressWarnings("unchecked")
    static <T> T deepCopy(T value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> copy.put(String.valueOf(key), deepCopy(item)));
            return (T) copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            list.forEach(item -> copy.add(deepCopy(item)));
            return (T) copy;
        }
        return value;
    }

    static List<String> sorted(Iterable<String> values) {
        List<String> copy = new ArrayList<>();
        values.forEach(copy::add);
        copy.sort(CODE_POINT_ORDER);
        return copy;
    }

    /**
     * Serializes maps, lists and scalars the way {@code json.dumps(sort_keys=True, separators=(",", ":"))} does.
     *
     * @param value value to process
     * @return the canonical JSON text
     */
    static String canonicalJson(Object value) {
        StringBuilder target = new StringBuilder();
        writeCanonical(value, target);
        return target.toString();
    }

    private static void writeCanonical(Object value, StringBuilder target) {
        if (value == null) {
            target.append("null");
        } else if (value instanceof String text) {
            writeAsciiString(text, target);
        } else if (value instanceof Boolean isFlagValue) {
            target.append(isFlagValue ? "true" : "false");
        } else if (value instanceof Map<?, ?> map) {
            target.append('{');
            boolean isFirst = true;
            for (String key : sorted(map.keySet().stream().map(String::valueOf).toList())) {
                if (!isFirst) {
                    target.append(',');
                }
                isFirst = false;
                writeAsciiString(key, target);
                target.append(':');
                Optional<Object> item = valueOf(map, key);
                if (item.isPresent()) {
                    writeCanonical(item.get(), target);
                } else {
                    target.append("null");
                }
            }
            target.append('}');
        } else if (value instanceof List<?> list) {
            target.append('[');
            for (int index = 0; index < list.size(); index++) {
                if (index > 0) {
                    target.append(',');
                }
                writeCanonical(list.get(index), target);
            }
            target.append(']');
        } else {
            target.append(value);
        }
    }

    private static Optional<Object> valueOf(Map<?, ?> map, String key) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (key.equals(String.valueOf(entry.getKey()))) {
                return Optional.ofNullable(entry.getValue());
            }
        }
        return Optional.empty();
    }

    /**
     * Writes a JSON string with every character outside printable ASCII escaped ({@code ensure_ascii=True}).
     *
     * @param text text to write
     * @param target target builder receiving the escaped text
     */
    private static void writeAsciiString(String text, StringBuilder target) {
        target.append('"');
        text.codePoints().forEach(point -> {
            switch (point) {
                case '"' -> target.append("\\\"");
                case '\\' -> target.append("\\\\");
                case '\b' -> target.append("\\b");
                case '\f' -> target.append("\\f");
                case '\n' -> target.append("\\n");
                case '\r' -> target.append("\\r");
                case '\t' -> target.append("\\t");
                default -> {
                    if (point < 0x20 || point > 0x7e) {
                        if (point <= 0xffff) {
                            appendUnicodeEscape(point, target);
                        } else {
                            // Python writes a supplementary character as its surrogate pair.
                            appendUnicodeEscape(Character.highSurrogate(point), target);
                            appendUnicodeEscape(Character.lowSurrogate(point), target);
                        }
                    } else {
                        target.appendCodePoint(point);
                    }
                }
            }
        });
        target.append('"');
    }

    private static void appendUnicodeEscape(int point, StringBuilder target) {
        target.append("\\u").append(String.format("%04x", point));
    }

    static String sha256Hex(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(content);
            StringBuilder hex = new StringBuilder(hashed.length * 2);
            for (byte item : hashed) {
                hex.append(Character.forDigit((item >> 4) & 0xf, 16));
                hex.append(Character.forDigit(item & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is not available", error);
        }
    }

    static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Names a value the way Python's {@code type(value).__name__} does, for identical validation messages.
     *
     * @param value value to process
     * @return the Python type name of the value
     */
    static String pythonTypeName(Object value) {
        if (value == null) {
            return "NoneType";
        }
        if (value instanceof Map) {
            return "dict";
        }
        if (value instanceof List) {
            return "list";
        }
        if (value instanceof String) {
            return "str";
        }
        if (value instanceof Boolean) {
            return "bool";
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return "int";
        }
        if (value instanceof Double || value instanceof Float) {
            return "float";
        }
        return value.getClass().getSimpleName();
    }

    /**
     * Renders a value the way Python's {@code repr} does, for identical validation messages.
     *
     * @param value value to process
     * @return the Python representation of the value
     */
    static String pythonRepr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof String text) {
            return pythonStringRepr(text);
        }
        if (value instanceof Map<?, ?> map) {
            StringBuilder target = new StringBuilder("{");
            boolean isFirst = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!isFirst) {
                    target.append(", ");
                }
                isFirst = false;
                target.append(pythonRepr(entry.getKey())).append(": ").append(pythonRepr(entry.getValue()));
            }
            return target.append('}').toString();
        }
        if (value instanceof List<?> list) {
            StringBuilder target = new StringBuilder("[");
            for (int index = 0; index < list.size(); index++) {
                if (index > 0) {
                    target.append(", ");
                }
                target.append(pythonRepr(list.get(index)));
            }
            return target.append(']').toString();
        }
        if (value instanceof Boolean isFlagValue) {
            return isFlagValue ? "True" : "False";
        }
        return String.valueOf(value);
    }

    private static String pythonStringRepr(String text) {
        char quote = text.indexOf('\'') >= 0 && text.indexOf('"') < 0 ? '"' : '\'';
        StringBuilder target = new StringBuilder().append(quote);
        text.codePoints().forEach(point -> {
            if (point == quote || point == '\\') {
                target.append('\\').appendCodePoint(point);
            } else if (point == '\n') {
                target.append("\\n");
            } else if (point == '\r') {
                target.append("\\r");
            } else if (point == '\t') {
                target.append("\\t");
            } else if (point < 0x20 || point == 0x7f) {
                target.append("\\x").append(String.format("%02x", point));
            } else {
                target.appendCodePoint(point);
            }
        });
        return target.append(quote).toString();
    }

    /**
     * Evaluates Python truthiness: {@code null}, {@code false}, zero, empty text and empty containers are false.
     *
     * @param value value to process
     * @return whether the value is truthy in Python
     */
    static boolean pythonTruth(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean isFlagValue) {
            return isFlagValue;
        }
        if (value instanceof String text) {
            return !text.isEmpty();
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0.0d;
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        if (value instanceof List<?> list) {
            return !list.isEmpty();
        }
        return true;
    }
}
