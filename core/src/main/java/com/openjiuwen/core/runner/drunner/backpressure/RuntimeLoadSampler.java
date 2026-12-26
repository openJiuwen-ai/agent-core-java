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
    private static final double PROCESS_CPU_UNAVAILABLE = Double.NaN;

    private final boolean isLivePlatform;
    private final MemoryMXBean suppliedHeap;
    private final OperatingSystemMXBean suppliedCpu;

    /**
     * Samples heap occupancy and process CPU from the running virtual machine.
     */
    public RuntimeLoadSampler() {
        this(true, null, null);
    }

    /**
     * Samples heap and CPU from the supplied management beans.
     *
     * @param memoryMxBean heap source; the running virtual machine is not queried
     * @param operatingSystemMxBean CPU source; the running virtual machine is not queried
     */
    RuntimeLoadSampler(MemoryMXBean memoryMxBean, OperatingSystemMXBean operatingSystemMxBean) {
        this(false, memoryMxBean, operatingSystemMxBean);
    }

    private RuntimeLoadSampler(boolean isLivePlatform, MemoryMXBean suppliedHeap,
            OperatingSystemMXBean suppliedCpu) {
        this.isLivePlatform = isLivePlatform;
        this.suppliedHeap = suppliedHeap;
        this.suppliedCpu = suppliedCpu;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public double memoryUsageRatio() {
        MemoryMXBean heapSource = heapBean();
        if (heapSource == null) {
            return Double.NaN;
        }
        MemoryUsage heap = heapSource.getHeapMemoryUsage();
        long capacity = heap.getMax();
        if (capacity <= 0L) {
            capacity = Runtime.getRuntime().maxMemory();
        }
        if (capacity <= 0L) {
            return Double.NaN;
        }
        return clampRatio((double) heap.getUsed() / (double) capacity);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public double cpuLoadRatio() {
        OperatingSystemMXBean cpuSource = cpuBean();
        if (cpuSource == null) {
            return Double.NaN;
        }
        double processShare = processCpuShare(cpuSource);
        if (!Double.isNaN(processShare)) {
            return clampRatio(processShare);
        }
        return loadAverageRatio(cpuSource);
    }

    private MemoryMXBean heapBean() {
        if (isLivePlatform) {
            return ManagementFactory.getPlatformMXBean(MemoryMXBean.class);
        }
        return suppliedHeap;
    }

    private OperatingSystemMXBean cpuBean() {
        if (isLivePlatform) {
            return ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
        }
        return suppliedCpu;
    }

    private static double processCpuShare(OperatingSystemMXBean cpuSource) {
        Class<com.sun.management.OperatingSystemMXBean> extendedOs = com.sun.management.OperatingSystemMXBean.class;
        if (!extendedOs.isInstance(cpuSource)) {
            return PROCESS_CPU_UNAVAILABLE;
        }
        double share = extendedOs.cast(cpuSource).getProcessCpuLoad();
        if (Double.isNaN(share) || share < 0.0d) {
            return PROCESS_CPU_UNAVAILABLE;
        }
        return share;
    }

    private static double loadAverageRatio(OperatingSystemMXBean cpuSource) {
        double systemLoad = cpuSource.getSystemLoadAverage();
        int processors = cpuSource.getAvailableProcessors();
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
