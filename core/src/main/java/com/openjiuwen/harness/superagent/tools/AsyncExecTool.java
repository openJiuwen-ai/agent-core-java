/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.tools;

import com.openjiuwen.harness.superagent.tools.AsyncProcessRegistry.AsyncJob;
import com.openjiuwen.harness.superagent.tools.AsyncProcessRegistry.AsyncOutcome;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.AbstractHarnessTool;
import com.openjiuwen.harness.tools.ToolOutput;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Asynchronous command tool.
 *
 * <p>{@code invoke} starts a command and returns immediately unless {@code wait}
 * is true. Completed background work is delivered by the registry through its
 * completion listener, which callers route back into the agent session.</p>
 *
 * <p>The command is always an argument list; shell strings are rejected so no
 * caller can smuggle a shell pipeline through this tool.</p>
 *
 * @since 0.1.17
 */
public final class AsyncExecTool extends AbstractHarnessTool {
    /** Stable tool id; also used in event payloads. */
    public static final String TOOL_ID = "superagent_exec";

    /** Stable tool name exposed to the model. */
    public static final String TOOL_NAME = "exec";

    private static final int DEFAULT_WAIT_SECONDS = 600;
    private static final int MIN_TIMEOUT_SECONDS = 1;
    private static final int MAX_TIMEOUT_SECONDS = 3600;

    private final AsyncProcessRegistry registry;

    public AsyncExecTool(AsyncProcessRegistry registry) {
        super(execCard());
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
    }

    @Override
    protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) {
        if (inputs == null || inputs.isEmpty()) {
            return ToolOutput.failure("exec: inputs must not be empty");
        }
        List<String> command;
        try {
            command = parseCommand(inputs.get("command"));
        } catch (IllegalArgumentException error) {
            return ToolOutput.failure("exec: " + error.getMessage());
        }
        Path workDir;
        try {
            workDir = parseWorkDir(inputs.get("workdir")).orElse(null);
        } catch (IllegalArgumentException error) {
            return ToolOutput.failure("exec: " + error.getMessage());
        }
        Duration timeout = Duration.ofSeconds(parseTimeout(inputs.get("timeout_seconds")));
        boolean shouldWait = parseBoolean(inputs.get("wait"), false);

        AsyncJob job;
        try {
            job = registry.start(command, workDir, timeout);
        } catch (IllegalStateException | IllegalArgumentException error) {
            return ToolOutput.failure("exec: " + error.getMessage());
        }
        if (!shouldWait) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("status", "started");
            payload.put("handle_id", job.handleId());
            payload.put("note", "result arrives as a message; use task_stop to cancel");
            return ToolOutput.success(payload);
        }
        return toToolOutput(job.await(Duration.ofSeconds(parseWaitSeconds(inputs.get("wait_seconds")))));
    }

    private static ToolOutput toToolOutput(AsyncOutcome outcome) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", outcome.status().name().toLowerCase(java.util.Locale.ROOT));
        payload.put("exit_code", outcome.exitCode());
        payload.put("output", outcome.output());
        payload.put("duration_ms", outcome.durationMillis());
        if (outcome.message() != null) {
            payload.put("message", outcome.message());
        }
        if (outcome.status() == AsyncProcessRegistry.AsyncStatus.SUCCEEDED) {
            return ToolOutput.success(payload);
        }
        return ToolOutput.failure(String.valueOf(payload));
    }

    private static List<String> parseCommand(Object value) {
        if (value instanceof String text) {
            throw new IllegalArgumentException(
                    "command must be an argument list, not a shell string");
        }
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException("command must be a non-empty array of strings");
        }
        List<String> command = new ArrayList<>(list.size());
        for (Object part : list) {
            if (!(part instanceof String text) || text.isBlank()) {
                throw new IllegalArgumentException("command entries must be non-blank strings");
            }
            command.add(text);
        }
        return command;
    }

    private static Optional<Path> parseWorkDir(Object value) {
        if (value == null || String.valueOf(value).isBlank()) {
            return Optional.empty();
        }
        try {
            Path candidate = Path.of(String.valueOf(value).strip());
            if (!candidate.isAbsolute()) {
                throw new IllegalArgumentException("workdir must be an absolute path");
            }
            if (!Files.isDirectory(candidate)) {
                throw new IllegalArgumentException("workdir does not exist: " + candidate);
            }
            return Optional.of(candidate.toRealPath());
        } catch (InvalidPathException error) {
            throw new IllegalArgumentException("workdir is not a valid path");
        } catch (java.io.IOException error) {
            throw new IllegalArgumentException("workdir cannot be resolved");
        }
    }

    private static int parseTimeout(Object value) {
        int seconds = parseInt(value, DEFAULT_WAIT_SECONDS);
        if (seconds < MIN_TIMEOUT_SECONDS) {
            return MIN_TIMEOUT_SECONDS;
        }
        return Math.min(seconds, MAX_TIMEOUT_SECONDS);
    }

    private static int parseWaitSeconds(Object value) {
        return parseTimeout(value);
    }

    private static boolean parseBoolean(Object value, boolean hasFallback) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String text) {
            return Boolean.parseBoolean(text.strip());
        }
        return hasFallback;
    }

    private static int parseInt(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.strip());
            } catch (NumberFormatException error) {
                return fallback;
            }
        }
        return fallback;
    }

    private static ToolCard execCard() {
        Map<String, Object> properties = new LinkedHashMap<>();
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("type", "array");
        command.put("items", Map.of("type", "string"));
        command.put("description", "Command as an argument list; shell strings are rejected.");
        properties.put("command", command);

        Map<String, Object> workdir = new LinkedHashMap<>();
        workdir.put("type", "string");
        workdir.put("description", "Absolute working directory. Defaults to the process directory.");
        properties.put("workdir", workdir);

        Map<String, Object> wait = new LinkedHashMap<>();
        wait.put("type", "boolean");
        wait.put("description", "When true the call blocks until the command finishes.");
        properties.put("wait", wait);

        Map<String, Object> timeout = new LinkedHashMap<>();
        timeout.put("type", "integer");
        timeout.put("description", "Timeout in seconds, 1-3600. Default 600.");
        properties.put("timeout_seconds", timeout);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("command"));

        return ToolCard.builder()
                .id(TOOL_ID)
                .name(TOOL_NAME)
                .description("Run a command in the background and return immediately, or wait for it.")
                .inputParams(schema)
                .build();
    }
}
