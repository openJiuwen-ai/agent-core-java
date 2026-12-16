/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import java.time.Instant;

/**
 * Evidence produced by one detector.
 *
 * @param detectorId detector that produced the signal
 * @param severity severity
 * @param evidence human-readable evidence
 * @param at detection time
 * @since 0.1.17
 */
public record StallSignal(String detectorId, Severity severity, String evidence, Instant at) {

    public StallSignal {
        if (detectorId == null || detectorId.isBlank()) {
            throw new IllegalArgumentException("detectorId must not be blank");
        }
        severity = severity == null ? Severity.SUSPECT : severity;
        at = at == null ? Instant.now() : at;
    }
}
