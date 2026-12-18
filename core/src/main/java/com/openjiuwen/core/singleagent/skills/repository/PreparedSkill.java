/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills.repository;

import java.nio.file.Path;
import java.util.Objects;

/**
 * One verified skill within a complete remote selection. Revision may be unknown.
 *
 * @since 0.1.19
 */
public record PreparedSkill(String sourceSkillId, String name, Path directory, String resolvedRevision,
                            String contentDigest, java.util.Set<String> executableFiles) {
    /**
     * Creates a prepared skill without executable files.
     *
     * @param sourceSkillId stable provider identifier
     * @param name effective skill name
     * @param directory host skill directory
     * @param resolvedRevision provider revision, when available
     * @param contentDigest digest of the verified directory
     */
    public PreparedSkill(String sourceSkillId, String name, Path directory, String resolvedRevision,
            String contentDigest) {
        this(sourceSkillId, name, directory, resolvedRevision, contentDigest, java.util.Set.of());
    }

    /**
     * Creates a verified skill entry and normalizes its directory.
     */
    public PreparedSkill {
        if (sourceSkillId == null || sourceSkillId.isBlank() || name == null || name.isBlank()
                || contentDigest == null || contentDigest.isBlank()) {
            throw new IllegalArgumentException("Incomplete prepared skill identity");
        }
        executableFiles = java.util.Set.copyOf(executableFiles);
        directory = Objects.requireNonNull(directory).toAbsolutePath().normalize();
        if (!name.equals(directory.getFileName().toString())) {
            throw new IllegalArgumentException("Skill name must match installation directory: " + directory);
        }
    }
}
