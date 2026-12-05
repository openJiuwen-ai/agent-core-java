/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import java.time.Instant;

/**
 * Audit record of one intervention attempt.
 *
 * @param intervention intervention
 * @param at attempt time
 * @param applied whether the host applied it
 * @param outcome outcome text
 * @since 0.1.17
 */
public record InterventionRecord(Intervention intervention, Instant at, boolean applied, String outcome) {

    public InterventionRecord {
        if (intervention == null) {
            throw new IllegalArgumentException("intervention must not be null");
        }
        at = at == null ? Instant.now() : at;
    }

    /** Detector that produced the evidence. */
    public String detectorId() {
        return intervention.detectorId();
    }

    /** Human-readable reason reported by the intervention. */
    public String reason() {
        return intervention.reason();
    }

    /** Worker the intervention targets. */
    public String workerId() {
        return intervention.workerId();
    }
}
