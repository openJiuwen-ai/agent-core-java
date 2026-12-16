/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable description of one worker to create.
 *
 * @param workerId stable worker identifier, unique within a tenant
 * @param kind execution shape (solo agent or team)
 * @param title short human-readable name used in reports and delivery
 * @param workspace absolute workspace root the worker may touch
 * @param initialTask the task brief handed to the worker
 * @param allowedTools tool ids this worker may use; empty means "profile default"
 * @param modeProfile prompt/tool profile name
 * @param modelProfile model profile name, or {@code null} for the default
 * @param metadata free-form attributes carried through without interpretation
 * @since 0.1.17
 */
public record WorkerSpec(
        String workerId,
        WorkerKind kind,
        String title,
        Path workspace,
        String initialTask,
        List<String> allowedTools,
        String modeProfile,
        String modelProfile,
        Map<String, Object> metadata) {

    /**
     * Metadata key carrying the paths a worker will modify.
     *
     * <p>The value is a list of path strings. Write-intent admission only
     * blocks concurrent workers with overlapping declarations here; the
     * workspace itself is a sandbox scope, not a write claim.</p>
     */
    public static final String WRITE_PATHS_METADATA_KEY = "write_paths";

    public WorkerSpec {
        workerId = requireText(workerId, "workerId");
        kind = Objects.requireNonNull(kind, "kind must not be null");
        title = requireText(title, "title");
        workspace = requireAbsolute(workspace);
        initialTask = requireText(initialTask, "initialTask");
        allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.strip();
    }

    private static Path requireAbsolute(Path workspace) {
        Objects.requireNonNull(workspace, "workspace must not be null");
        if (!workspace.isAbsolute()) {
            throw new IllegalArgumentException("workspace must be an absolute path");
        }
        return workspace;
    }
}
