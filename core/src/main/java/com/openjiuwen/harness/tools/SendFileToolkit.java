/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Prepares existing project files as downloadable attachments for the current
 * WebUI conversation. Paths must be regular, non-sensitive files inside the
 * session workspace; the toolkit never sends files to other users or external
 * channels and exposes its checks through the {@link #getTools()} tool set.
 *
 * @since 0.1.18
 */
public final class SendFileToolkit {
    /** Maximum size of one delivered file: 4 MiB. */
    public static final long MAX_FILE_BYTES = 4L * 1024 * 1024;

    /** Name of the registered send-file tool. */
    public static final String TOOL_NAME = "send_file_to_user";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Workspace entry names that must never be delivered: traversal, VCS data, credentials, env config. */
    private static final Set<String> SENSITIVE_ENTRY_NAMES = Set.of("..", ".git", ".ssh", "apiconfig.json");

    private final Path workspace;
    private final String channelId;

    public SendFileToolkit(Path workspace) {
        this(workspace, "web");
    }

    public SendFileToolkit(String requestId, String sessionId, String channelId,
            Map<String, Object> metadata, String projectDir, String teamWorkspaceRoot) {
        this(projectDir == null || projectDir.isBlank() ? null : Path.of(projectDir), channelId);
    }

    private SendFileToolkit(Path workspace, String channelId) {
        this.workspace = workspace == null ? null : workspace.toAbsolutePath().normalize();
        this.channelId = channelId;
    }

    /**
     * Prepare the requested files and return the serialized preparation result.
     *
     * @param paths single absolute path or JSON-encoded array of absolute paths
     * @param targetChannels target channel list, or {@code null} for the WebUI conversation
     * @return JSON string of the preparation result
     */
    public String sendFile(Object paths, Object targetChannels) {
        return stringify(prepareFiles(paths, targetChannels));
    }

    private static String stringify(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("JSON serialization failed", error);
        }
    }

    /**
     * Validate the requested paths and build the attachment descriptors.
     *
     * @param paths single absolute path or JSON-encoded array of absolute paths
     * @param targetChannels target channel list, or {@code null} for the WebUI conversation
     * @return success result with one descriptor per file, or a failure result
     */
    public Map<String, Object> prepareFiles(Object paths, Object targetChannels) {
        if (Thread.currentThread().isInterrupted()) {
            return failure("CANCELLED", "File delivery was cancelled.");
        }
        if (!"web".equals(this.channelId) || !webOnly(targetChannels)) {
            return failure("UNSUPPORTED_CHANNEL",
                    "File delivery currently supports the WebUI channel only.");
        }
        if (this.workspace == null) {
            return failure("WORKSPACE_REQUIRED",
                    "File delivery requires the current session project directory.");
        }
        try {
            List<String> requested = paths(paths);
            if (requested.isEmpty() || requested.size() > 16) {
                return failure("INVALID_ARGUMENT", "Provide between 1 and 16 file paths.");
            }
            List<Map<String, Object>> files = new ArrayList<>();
            for (String raw : requested.stream().distinct().toList()) {
                Path file = validate(raw);
                long size = Files.size(file);
                if (size > MAX_FILE_BYTES) {
                    return failure("FILE_TOO_LARGE", "Each delivered file must be at most 4 MiB.");
                }
                String mime = Files.probeContentType(file);
                Map<String, Object> descriptor = new LinkedHashMap<>();
                descriptor.put("name", file.getFileName().toString());
                descriptor.put("path", file.toString());
                descriptor.put("size", size);
                descriptor.put("mime_type", mime == null ? "application/octet-stream" : mime);
                files.add(descriptor);
            }
            return Map.of("success", true, "files", files, "status", "prepared",
                    "message", "Files prepared for the current WebUI conversation.");
        } catch (IllegalArgumentException | SecurityException error) {
            return failure("FORBIDDEN_PATH", "Use regular, non-sensitive files inside the current project.");
        } catch (IOException error) {
            return failure("FILE_UNAVAILABLE", "The file does not exist or cannot be read.");
        }
    }

    /**
     * Build the tool set that exposes file delivery to the master.
     *
     * @return the send-file tool
     */
    public List<Tool> getTools() {
        Map<String, Map<String, Object>> properties = new LinkedHashMap<>();
        properties.put("abs_file_path_list", Map.<String, Object>of("type", "string", "description",
                "Absolute file path, or a JSON-encoded array of absolute file paths in the current project."));
        properties.put("target_channels", Map.<String, Object>of("type", "array",
                "items", Map.of("type", "string"),
                "description", "Omit to deliver to this WebUI conversation. Only web is supported."));
        ToolCard card = ToolCard.builder().id("swarm.files.send").name(TOOL_NAME)
                .description("Deliver existing project files as downloadable attachments in the current "
                        + "WebUI chat. Maximum 16 files, 4 MiB each. Does not send files to other users "
                        + "or external channels.")
                .inputParams(Map.of("type", "object", "properties", properties,
                        "required", List.of("abs_file_path_list"), "additionalProperties", false))
                .build();
        return List.of(new LocalFunction(card, args -> this.prepareFiles(args.get("abs_file_path_list"),
                args.get("target_channels"))));
    }

    private Path validate(String raw) throws IOException {
        Path path = Path.of(raw);
        if (!path.isAbsolute() || !path.normalize().startsWith(this.workspace)) {
            throw new SecurityException("unbound file");
        }
        for (Path part : path) {
            if (isSensitiveName(part.toString().toLowerCase(Locale.ROOT))) {
                throw new SecurityException("private file");
            }
        }
        for (Path current = path; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) {
                throw new SecurityException("symbolic link");
            }
        }
        Path real = path.toRealPath();
        if (!real.startsWith(this.workspace.toRealPath())
                || !Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)) {
            throw new SecurityException("not a project file");
        }
        return real;
    }

    private static boolean isSensitiveName(String name) {
        if (SENSITIVE_ENTRY_NAMES.contains(name) || name.startsWith(".env")) {
            return true;
        }
        return name.endsWith(".pem") || name.endsWith(".key");
    }

    @SuppressWarnings("unchecked")
    private static List<String> paths(Object input) throws IOException {
        List<String> value = (List<String>) input;
        if (input instanceof String text) {
            value = text.strip().startsWith("[")
                    ? MAPPER.readValue(text, List.class)
                    : List.of(text);
        }
        if (value == null) {
            throw new IllegalArgumentException("expected file paths");
        }
        List<String> result = new ArrayList<>();
        for (Object item : value) {
            if (!(item instanceof String path) || path.isBlank()) {
                throw new IllegalArgumentException("expected a nonempty path");
            }
            result.add(path);
        }
        return result;
    }

    private static boolean webOnly(Object channels) {
        return channels == null
                || channels instanceof List<?> list && list.stream().allMatch("web"::equals);
    }

    private static Map<String, Object> failure(String code, String message) {
        return Map.of("success", false, "error", Map.of("code", code, "message", message));
    }
}
