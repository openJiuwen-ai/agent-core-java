/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.sentinel;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class InterventionTest {

    @Test
    void steerCarriesMessageAndEvidenceSource() {
        Intervention.Steer steer = new Intervention.Steer("w-1", "looping", "loop-fingerprint", "try another tool");

        assertThat(steer.workerId()).isEqualTo("w-1");
        assertThat(steer.reason()).isEqualTo("looping");
        assertThat(steer.detectorId()).isEqualTo("loop-fingerprint");
        assertThat(steer.message()).isEqualTo("try another tool");
    }

    @Test
    void restartCarriesCheckpoint() {
        Intervention.Restart restart = new Intervention.Restart("w-1", "stalled", "infra", "ckpt-9");

        assertThat(restart.workerId()).isEqualTo("w-1");
        assertThat(restart.detectorId()).isEqualTo("infra");
        assertThat(restart.checkpointId()).isEqualTo("ckpt-9");
    }

    @Test
    void escalateAbortAndPauseDispatchExposeTheSharedContract() {
        Intervention escalate = new Intervention.Escalate("w-1", "needs a human", "sentinel-policy");
        Intervention abort = new Intervention.Abort("w-1", "scope escape", "scope-violation");
        Intervention pause = new Intervention.PauseDispatch("master-1", "queue overloaded", "governor");

        assertThat(escalate.workerId()).isEqualTo("w-1");
        assertThat(escalate.reason()).isEqualTo("needs a human");
        assertThat(escalate.detectorId()).isEqualTo("sentinel-policy");
        assertThat(abort.detectorId()).isEqualTo("scope-violation");
        assertThat(pause.workerId()).isEqualTo("master-1");
        assertThat(pause.detectorId()).isEqualTo("governor");
    }

    @Test
    void recordsUseValueEquality() {
        assertThat(new Intervention.Steer("w-1", "r", "d", "m"))
                .isEqualTo(new Intervention.Steer("w-1", "r", "d", "m"));
        assertThat(new Intervention.Abort("w-1", "r", "d"))
                .isNotEqualTo(new Intervention.Escalate("w-1", "r", "d"));
    }
}
