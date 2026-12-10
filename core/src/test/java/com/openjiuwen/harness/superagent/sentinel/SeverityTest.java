/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SeverityTest {

    @Test
    void severitiesAreOrderedFromLeastToMostEscalated() {
        assertThat(Severity.values()).containsExactly(
                Severity.INFO, Severity.SUSPECT, Severity.STALLED, Severity.VIOLATION);
        assertThat(Severity.SUSPECT.ordinal()).isGreaterThan(Severity.INFO.ordinal());
        assertThat(Severity.STALLED.ordinal()).isGreaterThan(Severity.SUSPECT.ordinal());
        assertThat(Severity.VIOLATION.ordinal()).isGreaterThan(Severity.STALLED.ordinal());
    }

    @Test
    void verdictsExposeTheEscalationLadder() {
        assertThat(SentinelVerdict.values()).containsExactly(
                SentinelVerdict.CONTINUE,
                SentinelVerdict.STEER,
                SentinelVerdict.RESTART,
                SentinelVerdict.ESCALATE,
                SentinelVerdict.ABORT);
    }
}
