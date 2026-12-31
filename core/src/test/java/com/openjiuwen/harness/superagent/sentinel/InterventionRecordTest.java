/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InterventionRecordTest {

    private static final Instant AT = Instant.parse("2026-11-18T10:00:00Z");

    @Test
    void missingInterventionIsRejected() {
        assertThatThrownBy(() -> new InterventionRecord(null, AT, true, "applied"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("intervention");
    }

    @Test
    void missingTimestampFallsBackToNow() {
        InterventionRecord record = new InterventionRecord(
                new Intervention.Abort("w-1", "scope", "scope-violation"), null, true, "applied");

        assertThat(record.at()).isNotNull();
    }

    @Test
    void accessorsDelegateToTheIntervention() {
        InterventionRecord record = new InterventionRecord(
                new Intervention.Steer("w-7", "looping", "loop-fingerprint", "change course"),
                AT, false, "cooldown");

        assertThat(record.workerId()).isEqualTo("w-7");
        assertThat(record.detectorId()).isEqualTo("loop-fingerprint");
        assertThat(record.isApplied()).isFalse();
        assertThat(record.outcome()).isEqualTo("cooldown");
        assertThat(record.at()).isEqualTo(AT);
    }
}
