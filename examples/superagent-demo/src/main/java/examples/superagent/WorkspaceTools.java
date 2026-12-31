/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.superagent;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * A tool the demo host gives its Workers on top of the command tools the runtime registers.
 *
 * <p>It shows the simplest way to extend a tier: build a {@link LocalFunction} and register it
 * on the agent the factory port returns. Each registration uses a resource id of its own,
 * because the resource manager is process-wide and a repeated id resolves to the instance
 * that registered first.</p>
 */
final class WorkspaceTools {

    /** Model-visible tool name. */
    static final String LIST_FILES = "list_workspace_files";

    private static final int MAX_DEPTH = 3;

    private WorkspaceTools() {
    }

    /**
     * List the files under a directory of a workspace, with their sizes.
     *
     * @param root workspace the tool may read
     * @param instanceKey text that makes this registration's resource id unique
     * @return a read-only tool bound to that workspace
     */
    static Tool listWorkspaceFiles(Path root, String instanceKey) {
        Map<String, Object> path = new LinkedHashMap<>();
        path.put("type", "string");
        path.put("description", "Directory to list, relative to the workspace. Omit it to list the whole workspace.");
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of("path", path));
        schema.put("required", List.of());
        ToolCard card = ToolCard.builder()
                .id("demo_list_workspace_files." + instanceKey)
                .name(LIST_FILES)
                .description("List the files under a directory of the worker's workspace with their size in bytes. "
                        + "Read-only.")
                .inputParams(schema)
                .build();
        return new LocalFunction(card, inputs -> listFiles(root, inputs == null ? null : inputs.get("path")));
    }

    private static Map<String, Object> listFiles(Path root, Object requested) {
        Path directory = root;
        if (requested != null && !String.valueOf(requested).isBlank()) {
            directory = root.resolve(String.valueOf(requested).strip()).normalize();
            if (!directory.startsWith(root)) {
                return failure("PATH_OUTSIDE_WORKSPACE", "The path must stay inside the workspace.");
            }
            if (!Files.isDirectory(directory)) {
                return failure("NOT_A_DIRECTORY", "No directory at " + directory);
            }
        }
        List<Map<String, Object>> files = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(directory, MAX_DEPTH)) {
            Path base = directory;
            paths.filter(Files::isRegularFile)
                    .map(path -> Map.<String, Object>of("path", base.relativize(path).toString(),
                            "size", sizeOf(path)))
                    .forEach(files::add);
        } catch (IOException error) {
            return failure("WORKSPACE_UNREADABLE", String.valueOf(error.getMessage()));
        }
        return Map.of("success", true, "directory", root.relativize(directory).toString(), "files", files);
    }

    private static Map<String, Object> failure(String code, String message) {
        return Map.of("success", false, "error", Map.of("code", code, "message", message));
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException error) {
            return -1;
        }
    }
}
