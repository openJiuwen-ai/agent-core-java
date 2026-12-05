/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.verifier;

import java.util.List;
import java.util.Objects;

/**
 * Outcome of one verification run.
 *
 * <p>{@code UNVERIFIABLE} is never treated as acceptance: the caller must
 * escalate to a human or replace the check with an executable one.</p>
 *
 * @since 0.1.17
 */
public sealed interface VerificationResult
        permits VerificationResult.Accept, VerificationResult.Reject, VerificationResult.Unverifiable {
    /**
     * Whether the task may be reported as done.
     *
     * @return {@code true} only when this result is an {@link Accept}
     */
    default boolean accepted() {
        return this instanceof Accept;
    }

    /** Verification passed. */
    record Accept(List<String> evidence) implements VerificationResult {
        public Accept {
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
        }
    }

    /**
     * Verification failed.
     *
     * @param missing failed required checks
     * @param evidence observed evidence, including failed optional checks
     */
    record Reject(List<String> missing, List<String> evidence) implements VerificationResult {
        public Reject {
            missing = missing == null ? List.of() : List.copyOf(missing);
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
        }
    }

    /** Verification could not decide; never a silent accept. */
    record Unverifiable(String reason) implements VerificationResult {
        public Unverifiable {
            Objects.requireNonNull(reason, "reason must not be null");
        }
    }
}
