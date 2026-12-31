/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.logging.LoggerProtocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tool call helpers shared by the defenses.
 *
 * <p>Tool arguments reach a rail either as a map or as a JSON string, depending on the
 * model client; both are normalized here so every defense sees the same shape.</p>
 *
 * @since 0.1.19
 */
final class AgentGuardToolCall {
    private static final LoggerProtocol LOGGER = Loggers.COMMON;

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String NESTED_INPUTS_KEY = "inputs";

    private AgentGuardToolCall() {
        throw new UnsupportedOperationException("utility class");
    }

    /**
     * Parses tool arguments into a plain map.
     *
     * @param rawArgs arguments object, map or JSON string
     * @return parsed arguments, empty when they cannot be parsed
     */
    static Map<String, Object> parseArguments(Object rawArgs) {
        if (rawArgs instanceof Map<?, ?> map) {
            return copyEntries(map);
        }
        if (rawArgs instanceof String text && !text.isBlank()) {
            return parseJsonArguments(text);
        }
        return new LinkedHashMap<>();
    }

    private static Map<String, Object> copyEntries(Map<?, ?> map) {
        Map<String, Object> parsed = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                parsed.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return parsed;
    }

    private static Map<String, Object> parseJsonArguments(String text) {
        try {
            return copyEntries(OBJECT_MAPPER.readValue(text, Map.class));
        } catch (JsonProcessingException exception) {
            LOGGER.debug("[agent-guard] tool arguments are not a JSON object: {}",
                    exception.getOriginalMessage());
            return new LinkedHashMap<>();
        }
    }

    /**
     * Extracts path candidates from parsed tool arguments.
     *
     * <p>Values with a URI scheme are skipped so a URL is never treated as a file path;
     * list values contribute one candidate per string element. Path keys nested in an
     * {@code inputs} sub-map are scanned too.</p>
     *
     * @param arguments parsed tool arguments
     * @param excludedKeys argument keys to skip, used when the caller already handled them
     * @return path candidates in argument-key order
     */
    static List<String> pathCandidatesOf(Map<String, Object> arguments, List<String> excludedKeys) {
        List<String> candidates = new ArrayList<>();
        if (arguments == null || arguments.isEmpty()) {
            return candidates;
        }
        collectCandidates(arguments, excludedKeys, candidates);
        Object nested = arguments.get(NESTED_INPUTS_KEY);
        if (nested instanceof Map<?, ?> nestedMap) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            nestedMap.forEach((key, value) -> normalized.put(String.valueOf(key), value));
            collectCandidates(normalized, excludedKeys, candidates);
        }
        return candidates;
    }

    private static void collectCandidates(Map<String, Object> arguments, List<String> excludedKeys,
                                          List<String> candidates) {
        for (String key : AgentGuardRules.PATH_CANDIDATE_KEYS) {
            if (excludedKeys != null && excludedKeys.contains(key)) {
                continue;
            }
            addValueCandidates(arguments.get(key), candidates);
        }
    }

    private static void addValueCandidates(Object value, List<String> candidates) {
        if (value instanceof String text) {
            addCandidate(text, candidates);
            return;
        }
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String text) {
                    addCandidate(text, candidates);
                }
            }
        }
    }

    private static void addCandidate(String value, List<String> candidates) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (value.contains("://")) {
            return;
        }
        candidates.add(value);
    }
}
