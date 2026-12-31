/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel.retro;

import java.time.Instant;

/**
 * Proposed detector threshold change.
 *
 * <p>Candidates are never applied automatically. The host validates them in
 * shadow mode and requires human approval, because an online threshold change is
 * hard to audit and hard to roll back.</p>
 *
 * @param detectorId detector identifier
 * @param currentValue current threshold
 * @param proposedValue proposed threshold
 * @param reason evidence-backed reason
 * @param sampleSize number of episodes the proposal is based on
 * @param createdAt creation time
 * @since 0.1.17
 */
public record ThresholdProposal(String detectorId, double currentValue, double proposedValue,
                                String reason, int sampleSize, Instant createdAt) {

    public ThresholdProposal {
        if (detectorId == null || detectorId.isBlank()) {
            throw new IllegalArgumentException("detectorId must not be blank");
        }
        if (!Double.isFinite(currentValue) || !Double.isFinite(proposedValue)) {
            throw new IllegalArgumentException("threshold values must be finite");
        }
        if (sampleSize < 1) {
            throw new IllegalArgumentException("sampleSize must be at least 1");
        }
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }
}
