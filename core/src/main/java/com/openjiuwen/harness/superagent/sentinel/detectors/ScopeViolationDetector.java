/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.detectors;

import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.sentinel.LivenessDetector;
import com.openjiuwen.harness.superagent.sentinel.Severity;
import com.openjiuwen.harness.superagent.sentinel.StallSignal;
import com.openjiuwen.harness.superagent.sentinel.WorkerObservation;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Fires when a worker writes outside the declared action scope.
 *
 * <p>This is the only detector allowed to produce {@link Severity#VIOLATION},
 * and a violation may be aborted without a model verdict.</p>
 *
 * <p>Path comparison uses normalized absolute paths. When the contract declares
 * no allowed paths, only the workspace root is allowed; if no workspace root is
 * configured the detector stays silent rather than guessing.</p>
 *
 * @since 0.1.17
 */
public final class ScopeViolationDetector implements LivenessDetector {
    /** Stable identifier. */
    public static final String ID = "scope-violation";

    private final Path workspaceRoot;

    /**
     * Create a detector.
     *
     * @param workspaceRoot canonical workspace root, or {@code null} when unknown
     */
    public ScopeViolationDetector(Path workspaceRoot) {
        this.workspaceRoot = workspaceRoot == null ? null : workspaceRoot.toAbsolutePath().normalize();
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Optional<StallSignal> evaluate(WorkerObservation observation, ProgressContract contract) {
        List<String> written = observation.writtenPaths();
        if (written.isEmpty() || observation.isTerminal()) {
            return Optional.empty();
        }
        List<String> allowed = contract.allowedScope().allowedPaths();
        if (allowed.isEmpty() && workspaceRoot == null) {
            return Optional.empty();
        }
        for (String raw : written) {
            Optional<Path> target = resolve(raw);
            if (target.isEmpty()) {
                continue;
            }
            if (!isAllowed(target.get(), allowed)) {
                String evidence = "write outside declared scope: " + target.get();
                return Optional.of(new StallSignal(ID, Severity.VIOLATION, evidence, Instant.now()));
            }
        }
        return Optional.empty();
    }

    /**
     * Normalize one raw path against the workspace root.
     *
     * @param raw raw path string
     * @return normalized absolute path, or empty when the input is blank or invalid
     */
    private Optional<Path> resolve(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            Path path = Path.of(raw);
            if (!path.isAbsolute() && workspaceRoot != null) {
                path = workspaceRoot.resolve(path);
            }
            return Optional.of(path.toAbsolutePath().normalize());
        } catch (InvalidPathException ignored) {
            return Optional.empty();
        }
    }

    private boolean isAllowed(Path target, List<String> allowed) {
        if (allowed.isEmpty()) {
            return workspaceRoot != null && target.startsWith(workspaceRoot);
        }
        for (String candidate : allowed) {
            Optional<Path> allowedPath = resolve(candidate);
            if (allowedPath.isPresent() && target.startsWith(allowedPath.get())) {
                return true;
            }
        }
        return false;
    }
}
