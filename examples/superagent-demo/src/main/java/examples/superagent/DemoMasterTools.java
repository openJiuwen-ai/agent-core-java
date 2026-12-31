/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.superagent;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The read-only tool the demo host lets the Master run itself.
 *
 * <p>Only tool names on the runtime's whitelist may be registered as Master
 * execution tools, and the service wraps every one of them in the execution
 * guard before registration: a sensitive path is refused before the file is
 * opened, and every string in the result is DLP-redacted. The tool here is
 * deliberately plain so the demo shows the guard's behaviour, not the tool's.</p>
 */
final class DemoMasterTools {

    /** Model-visible tool name; it is on the guard's whitelist. */
    static final String READ_FILE = "read_file";

    private static final int MAX_CHARS = 4_000;

    private DemoMasterTools() {
    }

    /**
     * Build the {@code read_file} tool the Master may call inside a user turn.
     *
     * @param root workspace the tool may read
     * @param instanceKey text that makes this registration's resource id unique
     * @return a read-only file tool bound to that workspace
     */
    static Tool readFile(Path root, String instanceKey) {
        Map<String, Object> path = new LinkedHashMap<>();
        path.put("type", "string");
        path.put("description", "File to read, relative to the workspace.");
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of("path", path));
        schema.put("required", List.of("path"));
        ToolCard card = ToolCard.builder()
                .id("demo_master_read_file." + instanceKey)
                .name(READ_FILE)
                .description("Read a small text file from the workspace. Read-only; sensitive paths are refused "
                        + "by the runtime guard.")
                .inputParams(schema)
                .build();
        return new LocalFunction(card, inputs -> read(root, inputs == null ? null : inputs.get("path")));
    }

    private static Map<String, Object> read(Path root, Object requested) {
        if (requested == null || String.valueOf(requested).isBlank()) {
            return failure("MISSING_PATH", "The path argument is required.");
        }
        Path file = root.resolve(String.valueOf(requested).strip()).normalize();
        if (!file.startsWith(root)) {
            return failure("PATH_OUTSIDE_WORKSPACE", "The path must stay inside the workspace.");
        }
        if (!Files.isRegularFile(file)) {
            return failure("NOT_A_FILE", "No file at " + root.relativize(file));
        }
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            if (content.length() > MAX_CHARS) {
                content = content.substring(0, MAX_CHARS) + "...[truncated]";
            }
            return Map.of("success", true, "data", Map.of(
                    "path", root.relativize(file).toString(), "content", content));
        } catch (IOException error) {
            return failure("FILE_UNREADABLE", String.valueOf(error.getMessage()));
        }
    }

    private static Map<String, Object> failure(String code, String message) {
        return Map.of("success", false, "error", Map.of("code", code, "message", message));
    }
}
