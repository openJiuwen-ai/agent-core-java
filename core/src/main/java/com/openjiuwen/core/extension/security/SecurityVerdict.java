/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.security;

import java.util.List;
import java.util.Objects;

/**
 * Verdict of an artifact inspection.
 *
 * <p>Findings are collected rather than thrown one at a time so a plugin author sees every problem
 * with the artifact in a single pass instead of fixing them one rejection at a time.</p>
 *
 * @param isSafe   whether the artifact may be extracted
 * @param findings human readable reasons, empty when {@code isSafe} is {@code true}
 */
public record SecurityVerdict(boolean isSafe, List<String> findings) {

    public SecurityVerdict {
        findings = findings == null ? List.of() : List.copyOf(findings);
    }

    /**
     * A clean verdict.
     *
     * @return an accepting verdict with no findings
     */
    public static SecurityVerdict accept() {
        return new SecurityVerdict(true, List.of());
    }

    /**
     * A rejecting verdict.
     *
     * @param findings why the artifact was rejected
     * @return a rejecting verdict
     */
    public static SecurityVerdict reject(String... findings) {
        Objects.requireNonNull(findings, "findings");
        return new SecurityVerdict(false, List.of(findings));
    }

    /**
     * A rejecting verdict from an existing list.
     *
     * @param findings why the artifact was rejected
     * @return a rejecting verdict
     */
    public static SecurityVerdict reject(List<String> findings) {
        return new SecurityVerdict(false, findings);
    }

    /**
     * Combined summary suitable for an exception message.
     *
     * @return the findings joined by {@code "; "}
     */
    public String summary() {
        return String.join("; ", findings);
    }
}
