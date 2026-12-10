/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.agentguard;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Session-keyed state shared by the agent-guard defenses inside one rail instance.
 */
final class AgentGuardState {
    static final long TURN_TTL_MILLIS = 5L * 60L * 1000L;
    static final long SCRIPT_TTL_MILLIS = 30L * 60L * 1000L;

    private final Map<String, SessionMemory> sessions = new ConcurrentHashMap<>();

    void noteSecrets(String sessionKey, Iterable<String> secrets) {
        if (secrets == null) {
            return;
        }
        SessionMemory memory = memory(sessionKey);
        long expiry = System.currentTimeMillis() + TURN_TTL_MILLIS;
        synchronized (memory) {
            for (String secret : secrets) {
                if (secret != null && secret.length() >= 8) {
                    memory.secrets.put(secret, expiry);
                }
            }
        }
    }

    List<String> secrets(String sessionKey) {
        SessionMemory memory = sessions.get(sessionKey);
        if (memory == null) {
            return List.of();
        }
        long now = System.currentTimeMillis();
        synchronized (memory) {
            memory.secrets.entrySet().removeIf(entry -> entry.getValue() < now);
            return List.copyOf(memory.secrets.keySet());
        }
    }

    void noteOutbound(String sessionKey) {
        SessionMemory memory = memory(sessionKey);
        synchronized (memory) {
            memory.priorOutboundUntil = System.currentTimeMillis() + TURN_TTL_MILLIS;
        }
    }

    boolean hasPriorOutbound(String sessionKey) {
        SessionMemory memory = sessions.get(sessionKey);
        if (memory == null) {
            return false;
        }
        synchronized (memory) {
            return memory.priorOutboundUntil > System.currentTimeMillis();
        }
    }

    void noteRisk(String sessionKey, String risk) {
        if (risk == null || risk.isBlank()) {
            return;
        }
        SessionMemory memory = memory(sessionKey);
        synchronized (memory) {
            expireRisks(memory);
            memory.risks.add(risk);
            memory.riskUntil = System.currentTimeMillis() + TURN_TTL_MILLIS;
        }
    }

    Set<String> risks(String sessionKey) {
        SessionMemory memory = sessions.get(sessionKey);
        if (memory == null) {
            return Set.of();
        }
        synchronized (memory) {
            expireRisks(memory);
            return Set.copyOf(memory.risks);
        }
    }

    void noteScript(String sessionKey, String path, String hash, List<String> flags) {
        if (path == null || path.isBlank()) {
            return;
        }
        SessionMemory memory = memory(sessionKey);
        synchronized (memory) {
            memory.scripts.put(normalizePath(path), new ScriptMark(
                    hash == null ? "" : hash,
                    flags == null ? List.of() : List.copyOf(flags),
                    System.currentTimeMillis() + SCRIPT_TTL_MILLIS
            ));
        }
    }

    ScriptMark scriptMatching(String sessionKey, String commandText) {
        SessionMemory memory = sessions.get(sessionKey);
        if (memory == null || commandText == null || commandText.isBlank()) {
            return null;
        }
        String normalizedCommand = commandText.replace('\\', '/').toLowerCase();
        long now = System.currentTimeMillis();
        synchronized (memory) {
            memory.scripts.entrySet().removeIf(entry -> entry.getValue().expiresAt() < now);
            for (Map.Entry<String, ScriptMark> entry : memory.scripts.entrySet()) {
                if (normalizedCommand.contains(entry.getKey()) && !entry.getValue().flags().isEmpty()) {
                    return entry.getValue();
                }
            }
        }
        return null;
    }

    private SessionMemory memory(String sessionKey) {
        String key = sessionKey == null || sessionKey.isBlank() ? "default" : sessionKey;
        return sessions.computeIfAbsent(key, ignored -> new SessionMemory());
    }

    private static void expireRisks(SessionMemory memory) {
        if (memory.riskUntil < System.currentTimeMillis()) {
            memory.risks.clear();
        }
    }

    private static String normalizePath(String path) {
        return path.replace('\\', '/').toLowerCase();
    }

    record ScriptMark(String hash, List<String> flags, long expiresAt) {
    }

    private static final class SessionMemory {
        private final Map<String, Long> secrets = new LinkedHashMap<>();
        private final Map<String, ScriptMark> scripts = new LinkedHashMap<>();
        private final Set<String> risks = new LinkedHashSet<>();
        private long priorOutboundUntil;
        private long riskUntil;
    }
}
