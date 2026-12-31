/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.interrupt;

import com.openjiuwen.core.session.AgentSessionApi;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * Selects pending tool state within the existing session state map.
 * Unscoped calls retain the original keys and persistence behavior.
 *
 * @since 2026-12-14
 */
public final class ToolExecutionState {
    private static final String DIGEST_ALGORITHM = "SHA-256";
    private static final String SCOPE_SEPARATOR = ":execution:";

    private ToolExecutionState() {
    }

    /**
     * Save state under the key derived from the session's request execution identity.
     *
     * @param session current session, may be {@code null}
     * @param key original state key
     * @param value pending state value
     */
    public static void save(AgentSessionApi session, String key, Object value) {
        if (session != null) {
            session.updateState(Map.of(selectKey(session, key), value));
        }
    }

    /**
     * Read pending state from the slot belonging to the current execution.
     *
     * @param session current session, may be {@code null}
     * @param key original state key
     * @return pending state, or empty when this execution has none
     */
    public static Optional<Object> load(AgentSessionApi session, String key) {
        if (session == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(session.getState(selectKey(session, key)));
    }

    /**
     * Clear only the pending state selected by the current request.
     *
     * @param session current session, may be {@code null}
     * @param key original state key
     */
    public static void clear(AgentSessionApi session, String key) {
        if (session == null) {
            return;
        }
        Map<String, Object> update = new HashMap<>();
        update.put(selectKey(session, key), null);
        session.updateState(update);
    }

    private static String selectKey(AgentSessionApi session, String key) {
        return session.executionScope()
                .map(executionId -> key + SCOPE_SEPARATOR + sha256(executionId))
                .orElse(key);
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance(DIGEST_ALGORITHM);
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }
}
