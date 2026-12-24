/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.session.session_controller;

import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Mirrors Python's {@code SessionPaths} in
 * {@code openjiuwen/core/session/session_controller/utils.py}.
 */
public final class SessionPaths {

    private static final Pattern SAFE_SESSION_ID = Pattern.compile("[A-Za-z0-9._-]+");

    private SessionPaths() {
    }

    public static Path agentDir(Path basePath, String agentId) {
        return basePath.resolve(agentId);
    }

    public static Path sessionsDir(Path basePath, String agentId) {
        return basePath.resolve(agentId).resolve("sessions");
    }

    public static Path metaFile(Path basePath, String agentId) {
        return sessionsDir(basePath, agentId).resolve("sessions.json");
    }

    public static Path sessionDir(Path basePath, String agentId, String sessionId) {
        validateSessionId(sessionId);
        Path sessionsDir = sessionsDir(basePath, agentId).normalize();
        Path resolved = sessionsDir.resolve(sessionId).normalize();
        if (!resolved.startsWith(sessionsDir) || resolved.equals(sessionsDir)) {
            throw new IllegalArgumentException("Invalid session ID: " + sessionId);
        }
        return resolved;
    }

    /**
     * A session id must be a single safe path segment. Reject separators,
     * drive/absolute prefixes and "." / ".." so session directories can never
     * be created or deleted outside the agent's sessions directory.
     *
     * @param sessionId session identifier to validate
     */
    public static void validateSessionId(String sessionId) {
        if (sessionId == null
                || sessionId.isBlank()
                || ".".equals(sessionId)
                || "..".equals(sessionId)
                || !SAFE_SESSION_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("Invalid session ID: " + sessionId);
        }
    }

    public static Path stateFile(Path sessionDir) {
        return sessionDir.resolve("state.data");
    }

    public static Path downstreamsDir(Path sessionDir) {
        return sessionDir.resolve("downstreams");
    }

    public static Path linkFile(Path sessionDir, String targetAgent, String targetSession) {
        return sessionDir.resolve("downstreams").resolve(targetAgent + "_" + targetSession + ".link");
    }
}
