/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.agentguard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * Appends defense events to {@code defense-events.jsonl} and keeps one backup
 * after the file exceeds the configured size.
 */
final class DefenseAuditLog {
    static final String FILE_NAME = "defense-events.jsonl";

    private static final Logger LOGGER = LoggerFactory.getLogger(DefenseAuditLog.class);

    private final Path file;
    private final long maxBytes;

    DefenseAuditLog(Path stateDir, long maxBytes) {
        this.file = stateDir == null ? null : stateDir.resolve(FILE_NAME);
        this.maxBytes = maxBytes > 0 ? maxBytes : AgentGuardConfig.DEFAULT_AUDIT_MAX_BYTES;
    }

    void write(String defense, String action, String reason, String tool, String session) {
        String line = toLine(defense, action, reason, tool, session);
        LOGGER.info("[agent-guard] {}", line);
        if (file == null) {
            return;
        }
        synchronized (this) {
            try {
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                rotateIfNeeded();
                Files.writeString(file, line + System.lineSeparator(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException exception) {
                throw new IllegalStateException("agent-guard audit write failed: " + file, exception);
            }
        }
    }

    private void rotateIfNeeded() throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) < maxBytes) {
            return;
        }
        Path backup = file.resolveSibling(FILE_NAME + ".1");
        Files.move(file, backup, StandardCopyOption.REPLACE_EXISTING);
    }

    private static String toLine(String defense, String action, String reason, String tool, String session) {
        return "{\"ts\":\"" + json(Instant.now().toString())
                + "\",\"defense\":\"" + json(defense)
                + "\",\"action\":\"" + json(action)
                + "\",\"reason\":\"" + json(reason)
                + "\",\"tool\":\"" + json(tool)
                + "\",\"session\":\"" + json(session) + "\"}";
    }

    private static String json(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }
}
