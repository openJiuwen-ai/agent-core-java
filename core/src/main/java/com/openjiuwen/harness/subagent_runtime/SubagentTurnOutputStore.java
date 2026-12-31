/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Stores one subagent turn's answer under the parent workspace.
 *
 * <p>Mirrors {@code openjiuwen/harness/subagent_runtime/output_file.py}: the answer of turn
 * {@code taskId} is written to {@code <workspace>/sub_agents/<subagentId>/outputs/<taskId>.md}.
 * The resolved path is validated so a crafted subagent id or task id can never escape the
 * {@code sub_agents/<subagentId>/outputs} directory.</p>
 *
 * @since 0.1.19
 */
public final class SubagentTurnOutputStore {

    /** Directory holding every subagent's data under the parent workspace. */
    public static final String SUB_AGENTS_DIR = "sub_agents";

    /** Directory holding the turn answers of one subagent. */
    public static final String OUTPUTS_DIR = "outputs";

    private static final String FILE_SUFFIX = ".md";

    private SubagentTurnOutputStore() {
    }

    /**
     * Resolves the parent agent's workspace root.
     *
     * @param parentAgent parent agent, may be {@code null}
     * @return absolute workspace root, the process working directory when unset
     */
    public static Path resolveParentWorkspaceRoot(DeepAgent parentAgent) {
        if (parentAgent == null) {
            return Paths.get("").toAbsolutePath().normalize();
        }
        Workspace workspace = parentAgent.getWorkspace();
        if (workspace != null) {
            String rootPath = workspace.getRootPath();
            if (rootPath != null && !rootPath.isBlank()) {
                return Paths.get(rootPath.strip()).toAbsolutePath().normalize();
            }
        }
        DeepAgentConfig config = parentAgent.deepConfig();
        Object configured = config == null ? null : config.getWorkspace();
        if (configured instanceof String text && !text.isBlank()) {
            return Paths.get(text.strip()).toAbsolutePath().normalize();
        }
        return Paths.get("").toAbsolutePath().normalize();
    }

    /**
     * Resolves the absolute output path of one turn.
     *
     * @param parentWorkspaceRoot parent workspace root
     * @param subagentId subagent id
     * @param taskId task id of the turn
     * @return absolute output file path
     * @throws IllegalArgumentException when the resolved path leaves the outputs directory
     */
    public static Path resolveOutputPath(Path parentWorkspaceRoot, String subagentId, String taskId) {
        Path root = parentWorkspaceRoot == null
                ? Paths.get("").toAbsolutePath().normalize()
                : parentWorkspaceRoot.toAbsolutePath().normalize();
        String safeSubagentId = subagentId == null ? "" : subagentId;
        String safeTaskId = taskId == null ? "" : taskId;
        Path base = root.resolve(SUB_AGENTS_DIR).resolve(safeSubagentId).resolve(OUTPUTS_DIR)
                .toAbsolutePath().normalize();
        Path path = base.resolve(safeTaskId + FILE_SUFFIX).toAbsolutePath().normalize();
        if (!path.startsWith(base) || path.equals(base)) {
            throw new IllegalArgumentException("unsafe subagent output path for " + safeSubagentId);
        }
        return path;
    }

    /**
     * Writes the turn answer and returns the absolute file path.
     *
     * @param parentWorkspaceRoot parent workspace root
     * @param subagentId subagent id
     * @param taskId task id of the turn
     * @param content answer text, {@code null} treated as empty
     * @return absolute path of the written file
     * @throws IllegalArgumentException when the resolved path is unsafe
     * @throws UncheckedIOException when the file cannot be written
     */
    public static String writeTurnOutput(Path parentWorkspaceRoot, String subagentId, String taskId,
            String content) {
        Path path = resolveOutputPath(parentWorkspaceRoot, subagentId, taskId);
        try {
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(path, content == null ? "" : content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to write subagent turn output: " + path, e);
        }
        return path.toString();
    }

    /**
     * Writes the turn answer under the parent agent's workspace.
     *
     * @param parentAgent parent agent, may be {@code null}
     * @param subagentId subagent id
     * @param taskId task id of the turn
     * @param content answer text, {@code null} treated as empty
     * @return absolute path of the written file
     */
    public static String writeTurnOutput(DeepAgent parentAgent, String subagentId, String taskId,
            String content) {
        return writeTurnOutput(resolveParentWorkspaceRoot(parentAgent), subagentId, taskId, content);
    }
}
