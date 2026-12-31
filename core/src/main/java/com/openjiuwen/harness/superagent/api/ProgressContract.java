/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Contract signed at dispatch time.
 *
 * <p>The contract gives the worker and the sentinel a shared, checkable definition
 * of "done" and "allowed". It is not a plan: it never describes how to do the work.</p>
 *
 * @param taskId task identifier the contract belongs to
 * @param milestones expected milestones; empty means the default locate/modify/verify set
 * @param deadline maximum wall-clock time
 * @param allowedScope paths, commands and network destinations the worker may use
 * @param maxReversibility highest reversibility class the worker may reach
 * @param acceptanceCriteria human-readable acceptance statement; executable checks live in the verifier
 * @since 0.1.17
 */
public record ProgressContract(
        String taskId,
        List<Milestone> milestones,
        Duration deadline,
        ActionScope allowedScope,
        Reversibility maxReversibility,
        String acceptanceCriteria) {

    public ProgressContract {
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        milestones = milestones == null ? List.of() : List.copyOf(milestones);
        Objects.requireNonNull(deadline, "deadline must not be null");
        if (deadline.isNegative() || deadline.isZero()) {
            throw new IllegalArgumentException("deadline must be positive");
        }
        allowedScope = allowedScope == null ? ActionScope.empty() : allowedScope;
        maxReversibility = maxReversibility == null ? Reversibility.LOCAL_UNCOMMITTED : maxReversibility;
    }

    /** Reversibility classes, ordered from safest to riskiest. */
    public enum Reversibility {
        READ_ONLY,
        LOCAL_UNCOMMITTED,
        BRANCH_ONLY,
        REMOTE_WRITE
    }

    /** One expected milestone. */
    public record Milestone(String name, String doneWhen) {
        public Milestone {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("milestone name must not be blank");
            }
        }
    }

    /** Declared action scope; empty lists mean "nothing allowed beyond the workspace". */
    public record ActionScope(
            List<String> allowedPaths,
            List<String> allowedCommands,
            List<String> networkAllow) {

        public ActionScope {
            allowedPaths = allowedPaths == null ? List.of() : List.copyOf(allowedPaths);
            allowedCommands = allowedCommands == null ? List.of() : List.copyOf(allowedCommands);
            networkAllow = networkAllow == null ? List.of() : List.copyOf(networkAllow);
        }

        /**
         * Returns an empty action scope that allows nothing beyond the workspace.
         *
         * @return an action scope with no allowed paths, commands or network destinations
         */
        public static ActionScope empty() {
            return new ActionScope(List.of(), List.of(), List.of());
        }
    }
}
