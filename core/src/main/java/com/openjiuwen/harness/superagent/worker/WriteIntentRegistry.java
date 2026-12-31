/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.worker;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pre-dispatch registration of the paths a worker intends to write.
 *
 * <p>Two workers editing the same file is the most common form of agent
 * self-conflict. Registering intent before dispatch turns a later merge
 * conflict into an admission decision.</p>
 *
 * @since 0.1.17
 */
public final class WriteIntentRegistry {
    private final Map<String, Intent> active = new ConcurrentHashMap<>();

    /** Declared write intent. */
    public record Intent(String workerId, String taskId, List<String> paths) {
        public Intent {
            if (workerId == null || workerId.isBlank()) {
                throw new IllegalArgumentException("workerId must not be blank");
            }
            paths = paths == null ? List.of() : List.copyOf(paths);
        }
    }

    /** Overlap between a requested intent and an active one. */
    public record Conflict(String path, Intent existing) {
    }

    /**
     * Register an intent.
     *
     * @param intent intent to register
     */
    public void register(Intent intent) {
        active.put(intent.workerId(), intent);
    }

    /**
     * Check for an overlapping intent held by another worker.
     *
     * @param intent requested intent
     * @return the first conflict, if any
     */
    public Optional<Conflict> check(Intent intent) {
        for (Intent existing : active.values()) {
            if (existing.workerId().equals(intent.workerId())) {
                continue;
            }
            Optional<Conflict> conflict = firstOverlap(intent, existing);
            if (conflict.isPresent()) {
                return conflict;
            }
        }
        return Optional.empty();
    }

    private static Optional<Conflict> firstOverlap(Intent requested, Intent existing) {
        for (String requestedPath : requested.paths()) {
            for (String held : existing.paths()) {
                if (overlaps(requestedPath, held)) {
                    return Optional.of(new Conflict(requestedPath, existing));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Release the intent of one worker.
     *
     * @param workerId worker whose intent is released; {@code null} is ignored
     */
    public void release(String workerId) {
        if (workerId != null) {
            active.remove(workerId);
        }
    }

    /**
     * Snapshot of all currently registered intents.
     *
     * @return registered intents; never {@code null}
     */
    public List<Intent> active() {
        return new ArrayList<>(active.values());
    }

    private static boolean overlaps(String left, String right) {
        String a = normalize(left);
        String b = normalize(right);
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        return a.equals(b) || a.startsWith(b + "/") || b.startsWith(a + "/");
    }

    private static String normalize(String path) {
        if (path == null || path.isBlank()) {
            return "";
        }
        try {
            return Path.of(path).normalize().toString().replace('\\', '/');
        } catch (InvalidPathException error) {
            return path.replace('\\', '/');
        }
    }
}
