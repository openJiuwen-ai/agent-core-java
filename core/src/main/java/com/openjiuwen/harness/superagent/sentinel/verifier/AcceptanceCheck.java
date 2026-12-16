/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.verifier;

import java.time.Duration;
import java.util.List;

/**
 * One executable acceptance check.
 *
 * <p>Acceptance criteria must be executable. Natural-language criteria are
 * rejected at dispatch time, which is cheaper than discovering them after the
 * work is done.</p>
 *
 * <p>Commands are argument lists, never shell strings, so that no check can
 * smuggle a shell pipeline into verification.</p>
 *
 * @since 0.1.17
 */
public sealed interface AcceptanceCheck
        permits AcceptanceCheck.CommandCheck, AcceptanceCheck.FileAssertion,
        AcceptanceCheck.DiffScopeCheck, AcceptanceCheck.TestRunCheck, AcceptanceCheck.ManualCheck {
    /**
     * Human-readable description, also used in audit records.
     *
     * @return the check description
     */
    String description();

    /**
     * Whether a failure of this check rejects the task.
     *
     * @return {@code true} when a failure rejects the task
     */
    boolean isRequired();

    /** Run a command and compare its exit code. */
    record CommandCheck(List<String> command, int expectExitCode, Duration timeout,
            String description, boolean isRequired) implements AcceptanceCheck {

        public CommandCheck {
            command = command == null ? List.of() : List.copyOf(command);
            if (command.isEmpty()) {
                throw new IllegalArgumentException("command must not be empty");
            }
            timeout = timeout == null ? Duration.ofMinutes(2) : timeout;
            if (timeout.isNegative() || timeout.isZero()) {
                throw new IllegalArgumentException("timeout must be positive");
            }
            description = description == null ? String.join(" ", command) : description;
        }

        /**
         * Convenience factory for a required command check.
         *
         * @param command command argument list to execute
         * @param expectExitCode expected process exit code
         * @param timeout maximum run duration
         * @param description human-readable check description
         * @return a required command check
         */
        public static CommandCheck required(List<String> command, int expectExitCode, Duration timeout,
                String description) {
            return new CommandCheck(command, expectExitCode, timeout, description, true);
        }
    }

    /** Assert something about a file inside the workspace. */
    record FileAssertion(String path, AssertionKind kind, String value,
            String description, boolean isRequired) implements AcceptanceCheck {

        public FileAssertion {
            if (path == null || path.isBlank()) {
                throw new IllegalArgumentException("path must not be blank");
            }
            kind = kind == null ? AssertionKind.EXISTS : kind;
            description = description == null ? kind + " " + path : description;
        }
    }

    /** Assert that the diff stays inside the allowed paths. */
    record DiffScopeCheck(List<String> allowedPaths, String description, boolean isRequired)
            implements AcceptanceCheck {

        public DiffScopeCheck {
            allowedPaths = allowedPaths == null ? List.of() : List.copyOf(allowedPaths);
            description = description == null ? "diff limited to " + allowedPaths : description;
        }
    }

    /** Run a test command and require a minimum pass ratio. */
    record TestRunCheck(List<String> command, Double minPassRatio, Duration timeout,
            String description, boolean isRequired) implements AcceptanceCheck {

        public TestRunCheck {
            command = command == null ? List.of() : List.copyOf(command);
            if (command.isEmpty()) {
                throw new IllegalArgumentException("command must not be empty");
            }
            minPassRatio = minPassRatio == null ? 1.0d : minPassRatio;
            if (minPassRatio < 0.0d || minPassRatio > 1.0d || !Double.isFinite(minPassRatio)) {
                throw new IllegalArgumentException("minPassRatio must be in [0,1]");
            }
            timeout = timeout == null ? Duration.ofMinutes(10) : timeout;
            description = description == null ? "tests: " + String.join(" ", command) : description;
        }
    }

    /** A check that can only be answered by a human or a model. */
    record ManualCheck(String question, String description, boolean isRequired) implements AcceptanceCheck {

        public ManualCheck {
            if (question == null || question.isBlank()) {
                throw new IllegalArgumentException("question must not be blank");
            }
            description = description == null ? "manual: " + question : description;
        }
    }

    /** Kinds of file assertions. */
    enum AssertionKind {
        EXISTS,
        NOT_EXISTS,
        CONTAINS,
        NOT_CONTAINS,
        MATCHES,
        MIN_BYTES
    }
}
