/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner.backpressure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import java.lang.management.MemoryMXBean;
import java.lang.management.OperatingSystemMXBean;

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

    @Test
    void cpuLoadRatioDividesSystemLoadByProcessors() {
        RuntimeLoadSampler sampler = samplerWithSystemLoad(2.0d, 4);

        assertThat(sampler.cpuLoadRatio()).isEqualTo(0.5d);
    }

    @Test
    void cpuLoadRatioClampsSystemLoadAboveProcessorCount() {
        RuntimeLoadSampler sampler = samplerWithSystemLoad(8.0d, 4);

        assertThat(sampler.cpuLoadRatio()).isEqualTo(1.0d);
    }

    @Test
    void cpuLoadRatioKeepsRepeatingSystemLoadRatioInUnitInterval() {
        RuntimeLoadSampler sampler = samplerWithSystemLoad(1.0d, 3);

        assertThat(sampler.cpuLoadRatio()).isCloseTo(1.0d / 3.0d, within(1.0e-15));
    }

    private static RuntimeLoadSampler samplerWithSystemLoad(double systemLoad, int processors) {
        OperatingSystemMXBean operatingSystem = mock(OperatingSystemMXBean.class);
        when(operatingSystem.getSystemLoadAverage()).thenReturn(systemLoad);
        when(operatingSystem.getAvailableProcessors()).thenReturn(processors);
        return new RuntimeLoadSampler(mock(MemoryMXBean.class), operatingSystem);
    }
}
