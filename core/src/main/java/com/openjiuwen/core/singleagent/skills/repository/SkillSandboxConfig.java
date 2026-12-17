/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills.repository;

import java.util.Objects;
import java.util.function.Function;

/**
 * Choose a fixed target, or resolve the authorized target from the current SDK session.
 *
 * @since 0.1.19
 */
public record SkillSandboxConfig(SkillSandboxTarget fixedTarget, Function<Object, SkillSandboxTarget> sessionTarget) {
    /**
     * Validates that the configuration selects exactly one target mode.
     */
    public SkillSandboxConfig {
        if ((fixedTarget == null) == (sessionTarget == null)) {
            throw new IllegalArgumentException("Configure exactly one sandbox target mode");
        }
    }

    /**
     * Uses the same authorized sandbox throughout the agent lifetime.
     *
     * @param target concrete sandbox authorized by the application
     * @return a fixed sandbox configuration
     */
    public static SkillSandboxConfig fixed(SkillSandboxTarget target) {
        return new SkillSandboxConfig(Objects.requireNonNull(target), null);
    }

    /**
     * Looks up the authorized sandbox for each SDK session.
     *
     * @param resolver application lookup for the current session
     * @return a session sandbox configuration
     */
    public static SkillSandboxConfig sessions(Function<Object, SkillSandboxTarget> resolver) {
        return new SkillSandboxConfig(null, Objects.requireNonNull(resolver));
    }
}
