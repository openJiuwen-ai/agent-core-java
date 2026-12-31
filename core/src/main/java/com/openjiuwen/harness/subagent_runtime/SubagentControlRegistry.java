/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Process-local cache of the {@link SubagentControl} owned by one parent agent and session.
 *
 * <p>A control owns the quota ledger, the live instances and the pools of one parent session, so
 * every orchestration entry point for that session must reach the same instance. The cache key is
 * {@code (identityHashCode(parentAgent), sessionId)}: two DeepAgent instances are never merged,
 * and a re-created session object with the same id reuses the control and only rebinds its parent
 * session.</p>
 *
 * @since 0.1.19
 */
public final class SubagentControlRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(SubagentControlRegistry.class);

    private static final Map<Key, SubagentControl> CONTROLS = new ConcurrentHashMap<>();

    private SubagentControlRegistry() {
    }

    /**
     * Resolves the control of one parent session, creating it on first use.
     *
     * @param parentAgent parent DeepAgent
     * @param session parent product session
     * @return control bound to {@code session}
     * @throws IllegalArgumentException when either argument is {@code null}
     */
    public static SubagentControl getControl(DeepAgent parentAgent, AgentSessionApi session) {
        if (parentAgent == null) {
            throw new IllegalArgumentException("parentAgent is required");
        }
        if (session == null) {
            throw new IllegalArgumentException("session is required");
        }
        String sessionId = session.getSessionId() == null ? "" : session.getSessionId();
        Key key = new Key(System.identityHashCode(parentAgent), sessionId);
        return CONTROLS.compute(key, (ignored, existing) -> {
            if (existing != null) {
                existing.setParentSession(session);
                existing.mergePersistedRecords();
                return existing;
            }
            SubagentControl created = new SubagentControl(parentAgent, sessionId,
                    SubagentRuntimeConfig.defaults(), session);
            try {
                created.hydrate();
            } catch (RuntimeException e) {
                LOGGER.warn("[SubagentControlRegistry] hydrate failed: session_id={} error={}",
                        sessionId, e.toString());
            }
            return created;
        });
    }

    /**
     * Returns the existing control of one parent session without creating it.
     *
     * @param parentAgent parent DeepAgent
     * @param sessionId parent session id
     * @return control, or {@code null} when the session has none
     */
    public static SubagentControl find(DeepAgent parentAgent, String sessionId) {
        if (parentAgent == null) {
            return null;
        }
        return CONTROLS.get(new Key(System.identityHashCode(parentAgent),
                sessionId == null ? "" : sessionId));
    }

    /**
     * Merges the persisted bucket of a parent session into its control, when one exists.
     *
     * <p>Idempotent and failure tolerant: the session-close path must never fail because of the
     * subagent namespace.</p>
     *
     * @param parentAgent parent DeepAgent
     * @param session parent product session
     */
    public static void mergeFor(DeepAgent parentAgent, AgentSessionApi session) {
        if (parentAgent == null || session == null) {
            return;
        }
        SubagentControl control = find(parentAgent, session.getSessionId());
        if (control == null) {
            return;
        }
        try {
            control.mergePersistedRecords();
        } catch (RuntimeException e) {
            LOGGER.debug("[SubagentControlRegistry] mergeFor failed: session_id={} error={}",
                    session.getSessionId(), e.toString());
        }
    }

    /**
     * Closes and drops the control of one parent session.
     *
     * @param parentAgent parent DeepAgent
     * @param sessionId parent session id
     * @param reason close reason recorded on the closed records
     */
    public static void releaseForSession(DeepAgent parentAgent, String sessionId, String reason) {
        if (parentAgent == null) {
            return;
        }
        Key key = new Key(System.identityHashCode(parentAgent), sessionId == null ? "" : sessionId);
        SubagentControl control = CONTROLS.remove(key);
        if (control == null) {
            return;
        }
        closeQuietly(control, reason);
    }

    /**
     * Closes and drops every control owned by one parent agent.
     *
     * @param parentAgent parent DeepAgent
     * @param reason close reason recorded on the closed records
     */
    public static void releaseAll(DeepAgent parentAgent, String reason) {
        if (parentAgent == null) {
            return;
        }
        int owner = System.identityHashCode(parentAgent);
        List<Key> owned = new ArrayList<>();
        for (Key key : CONTROLS.keySet()) {
            if (key.agentHash == owner) {
                owned.add(key);
            }
        }
        for (Key key : owned) {
            SubagentControl control = CONTROLS.remove(key);
            if (control != null) {
                closeQuietly(control, reason);
            }
        }
    }

    /**
     * Drops every cached control, closing each of them.
     *
     * @param reason close reason recorded on the closed records
     */
    public static void releaseEverything(String reason) {
        List<Key> keys = new ArrayList<>(CONTROLS.keySet());
        for (Key key : keys) {
            SubagentControl control = CONTROLS.remove(key);
            if (control != null) {
                closeQuietly(control, reason);
            }
        }
    }

    private static void closeQuietly(SubagentControl control, String reason) {
        try {
            control.close();
        } catch (RuntimeException e) {
            LOGGER.warn("[SubagentControlRegistry] control close failed: reason={} error={}",
                    reason, e.toString());
        }
    }

    /**
     * Cache key: one parent agent instance plus one session id.
     *
     * @param agentHash {@code System.identityHashCode} of the parent agent
     * @param sessionId parent session id
     */
    private record Key(int agentHash, String sessionId) {
    }
}
