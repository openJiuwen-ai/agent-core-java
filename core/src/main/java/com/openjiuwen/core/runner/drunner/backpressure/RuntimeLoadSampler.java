/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner.backpressure;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.OperatingSystemMXBean;
import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Samples JVM heap and process CPU for distributed-runner backpressure.
 *
 * @since 0.1.18
 */
public final class RuntimeLoadSampler implements LoadSampler {
    private final MemoryMXBean memoryMxBean;
    private final OperatingSystemMXBean operatingSystemMxBean;

    /**
     * Samples heap and process CPU from the platform management beans.
     */
    public RuntimeLoadSampler() {
        this(ManagementFactory.getMemoryMXBean(), ManagementFactory.getOperatingSystemMXBean());
    }

    RuntimeLoadSampler(MemoryMXBean memoryMxBean, OperatingSystemMXBean operatingSystemMxBean) {
        this.memoryMxBean = memoryMxBean;
        this.operatingSystemMxBean = operatingSystemMxBean;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public double memoryUsageRatio() {
        if (memoryMxBean == null) {
            return Double.NaN;
        }
        MemoryUsage heap = memoryMxBean.getHeapMemoryUsage();
        long max = heap.getMax();
        if (max <= 0L) {
            max = Runtime.getRuntime().maxMemory();
        }
        if (max <= 0L) {
            return Double.NaN;
        }
        return clampRatio((double) heap.getUsed() / (double) max);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public double cpuLoadRatio() {
        if (operatingSystemMxBean == null) {
            return Double.NaN;
        }
        if (operatingSystemMxBean instanceof com.sun.management.OperatingSystemMXBean sunOs) {
            double processCpu = sunOs.getProcessCpuLoad();
            if (processCpu >= 0.0d) {
                return clampRatio(processCpu);
            }
        }
        double systemLoad = operatingSystemMxBean.getSystemLoadAverage();
        int processors = operatingSystemMxBean.getAvailableProcessors();
        if (systemLoad < 0.0d || processors <= 0) {
            return Double.NaN;
        }
        return clampRatio(BigDecimal.valueOf(systemLoad)
                .divide(BigDecimal.valueOf(processors), 16, RoundingMode.HALF_EVEN)
                .doubleValue());
    }

    private static double clampRatio(double value) {
        if (Double.isNaN(value) || value < 0.0d) {
            return 0.0d;
        }
        return Math.min(1.0d, value);
    }
}
