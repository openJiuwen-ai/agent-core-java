/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.logging.LoggerProtocol;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Audit output of {@link AgentGuardRail}.
 *
 * <p>One line per hit, prefixed with {@code [agent-guard]}, and nothing when nothing
 * matched. The rail only logs; it never creates a directory, writes a file or rotates
 * anything, because storage is the downstream logging layer's decision.</p>
 *
 * <pre>
 * [agent-guard] {"ts":1765695322.183,"defense":"exfiltration_guard","mode":"enforce",
 *   "result":"blocked","tool":"bash","reason":"exfiltration-chain"}
 * </pre>
 *
 * @since 0.1.19
 */
final class AgentGuardAudit {

    /** Audit result when the defense blocked or rewrote something. */
    static final String RESULT_BLOCKED = "blocked";

    /** Audit result when the defense only recorded the hit. */
    static final String RESULT_OBSERVED = "observed";

    /** Audit result when the defense hit but did not act. */
    static final String RESULT_PASSED = "passed";

    /** Audit result when the defense threw. */
    static final String RESULT_ERROR = "error";

    private static final LoggerProtocol LOGGER = Loggers.COMMON;

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String FIELD_TS = "ts";
    private static final String FIELD_DEFENSE = "defense";
    private static final String FIELD_MODE = "mode";
    private static final String FIELD_RESULT = "result";
    private static final String FIELD_TOOL = "tool";
    private static final String FIELD_REASON = "reason";
    private static final String FIELD_EXTRA = "extra";

    private AgentGuardAudit() {
        throw new UnsupportedOperationException("utility class");
    }

    /**
     * Writes one audit line.
     *
     * @param defense defense identifier, or {@code internal} when the rail threw
     * @param mode    effective mode of that defense
     * @param result  one of {@code blocked}, {@code observed}, {@code passed}, {@code error}
     * @param tool    triggering tool name, empty when not related to a tool
     * @param reason  decision reason, several reasons joined with commas
     * @param flags   optional flags written as {@code {"flags": [...]}}
     */
    static void write(String defense, DefenseMode mode, String result, String tool, String reason,
                      List<String> flags) {
        Map<String, Object> event = new LinkedHashMap<>();
        // BigDecimal keeps the plain decimal form the audit format requires; a double would
        // be serialized in scientific notation once the epoch seconds exceed 1e7.
        event.put(FIELD_TS, BigDecimal.valueOf(System.currentTimeMillis(), 3));
        event.put(FIELD_DEFENSE, defense == null ? AgentGuardRules.INTERNAL : defense);
        event.put(FIELD_MODE, mode == null ? "" : mode.value());
        event.put(FIELD_RESULT, result == null ? RESULT_OBSERVED : result);
        event.put(FIELD_TOOL, tool == null ? "" : tool);
        event.put(FIELD_REASON, reason == null ? "" : reason);
        if (flags != null && !flags.isEmpty()) {
            event.put(FIELD_EXTRA, Map.of("flags", List.copyOf(flags)));
        }
        LOGGER.info("{} {}", AgentGuardRules.AUDIT_PREFIX, toJson(event));
    }

    private static String toJson(Map<String, Object> event) {
        try {
            return OBJECT_MAPPER.writeValueAsString(event);
        } catch (JsonProcessingException exception) {
            LOGGER.warning("[agent-guard] audit serialization failed: " + exception.getOriginalMessage());
            return "{\"" + FIELD_REASON + "\":\"audit-serialization-failed\"}";
        }
    }
}
