/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2027-2027. All rights reserved.
 */

package com.openjiuwen.core.singleagent.runbudget;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import org.junit.jupiter.api.Test;

/**
 * Checkpoint scheduling at the limits of the supported round counters.
 */
class RunBudgetCheckpointTest {
    @Test
    void maximumHardLimitPreservesNormalProgressAndStallCadence() {
        RunBudgetConfig config = RunBudgetConfig.builder().turnEnabled(true).hardLimit(Integer.MAX_VALUE).build();
        RunBudgetState state = RunBudgetState.initialize(config, new AgentCallbackContext());

        state.recordProgress(10, 50, 30);
        assertThat(state.getNextCheckpoint()).isEqualTo(40);
        state.recordStall(3, 10, 40);
        assertThat(state.getNextCheckpoint()).isEqualTo(50);
    }

    @Test
    void repeatedProgressCapsTheIntervalBeforeNarrowing() {
        RunBudgetConfig config = RunBudgetConfig.builder().turnEnabled(true)
                .progressIntervalStep(Integer.MAX_VALUE).build();
        RunBudgetState state = RunBudgetState.initialize(config, new AgentCallbackContext());

        state.recordProgress(config.getProgressIntervalStep(), config.getMaxCheckpointInterval(), 30);
        assertThat(state.getNextCheckpoint()).isEqualTo(80);
        state.recordProgress(config.getProgressIntervalStep(), config.getMaxCheckpointInterval(), 80);
        assertThat(state.getNextCheckpoint()).isEqualTo(130);
    }

    @Test
    void stallWithLargeStepStopsAtTheRoundAfterTheHardLimit() {
        RunBudgetConfig config = RunBudgetConfig.builder().turnEnabled(true)
                .hardLimit(200).progressIntervalStep(Integer.MAX_VALUE).build();
        RunBudgetState state = RunBudgetState.initialize(config, new AgentCallbackContext());

        state.recordStall(3, config.getProgressIntervalStep(), 30);
        assertThat(state.getNextCheckpoint()).isEqualTo(201);
    }
}
