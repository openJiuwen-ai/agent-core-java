/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.rails;

import com.openjiuwen.harness.superagent.worker.WorkerTelemetry;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Observation rail: records loop steps, tool fingerprints and model failures
 * into telemetry.
 *
 * <p>It never mutates the loop and never decides anything; the sentinel reads
 * the telemetry and decides.</p>
 *
 * @since 0.1.17
 */
public final class WorkerObservationRail extends AgentRail {
    /** Rail priority: observation runs after business rails. */
    public static final int RAIL_PRIORITY = 90;

    private static final String[] WRITE_TOOL_MARKERS = {"write", "edit", "create", "patch", "apply"};

    private static final String[] PATH_KEYS = {"path", "file_path", "filePath", "paths", "target",
        "destination"};

    private final WorkerTelemetry telemetry;

    public WorkerObservationRail(WorkerTelemetry telemetry) {
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry must not be null");
        setPriority(RAIL_PRIORITY);
    }

    public WorkerTelemetry telemetry() {
        return telemetry;
    }

    @Override
    public void beforeInvoke(AgentCallbackContext context) {
        telemetry.recordStep();
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        telemetry.recordStep();
    }

    @Override
    public void onModelException(AgentCallbackContext context) {
        telemetry.recordModelError();
    }

    @Override
    public void beforeTaskIteration(AgentCallbackContext context) {
        telemetry.recordStep();
    }

    @Override
    public void afterToolCall(AgentCallbackContext context) {
        if (!(context.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName() == null ? "" : inputs.getToolName();
        Object args = inputs.getToolArgs();
        String fingerprint = fingerprint(toolName, String.valueOf(args));
        telemetry.recordToolCall(fingerprint);
        if (isWriteTool(toolName)) {
            telemetry.recordArtifact();
            recordWrittenPaths(args);
        }
    }

    private void recordWrittenPaths(Object args) {
        if (!(args instanceof Map<?, ?> map)) {
            return;
        }
        for (String key : PATH_KEYS) {
            Object value = map.get(key);
            if (value instanceof String path) {
                telemetry.recordWrittenPath(path);
                continue;
            }
            if (value instanceof Iterable<?> paths) {
                recordWrittenPathItems(paths);
            }
            // Values that are neither a path string nor a list of path
            // strings carry no observable write target and are ignored.
        }
    }

    private void recordWrittenPathItems(Iterable<?> paths) {
        for (Object item : paths) {
            if (item instanceof String path) {
                telemetry.recordWrittenPath(path);
            }
        }
    }

    private static boolean isWriteTool(String toolName) {
        String lower = toolName.toLowerCase(Locale.ROOT);
        for (String marker : WRITE_TOOL_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String fingerprint(String toolName, String args) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((toolName + '\u0000' + args).getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(toolName).append(':');
            for (int i = 0; i < 8; i++) {
                out.append(String.format(Locale.ROOT, "%02x", hash[i]));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required", error);
        }
    }
}
