/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner.backpressure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RuntimeLoadSamplerTest {

    @Test
    void samplesHeapRatioInUnitInterval() {
        RuntimeLoadSampler sampler = new RuntimeLoadSampler();

        double memory = sampler.memoryUsageRatio();
        double cpu = sampler.cpuLoadRatio();

        assertThat(memory).isGreaterThanOrEqualTo(0.0d);
        assertThat(memory).isLessThanOrEqualTo(1.0d);
        if (!Double.isNaN(cpu)) {
            assertThat(cpu).isGreaterThanOrEqualTo(0.0d);
            assertThat(cpu).isLessThanOrEqualTo(1.0d);
        }
    }
}
