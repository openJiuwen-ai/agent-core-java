/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner.backpressure;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.runner.BackpressureConfig;
import com.openjiuwen.core.runner.mq.SubscriptionBase;

import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Samples runner load and decides prefetch, pause/resume, and rejection.
 *
 * <p>Hard caps (parallel agents, local queue depth) reject immediately.
 * Memory and CPU overloads first pause consumption; if they stay above
 * the threshold for {@link BackpressureConfig#getSustainedOverloadMillis()}
 * new tasks are rejected with {@link StatusCode#DIST_MESSAGE_QUEUE_BACKPRESSURE_REJECTED}.</p>
 *
 * @since 0.1.18
 */
public final class BackpressureController {
    private static final String REASON_MAX_PARALLEL_AGENTS = "max_parallel_agents";
    private static final String REASON_QUEUE_DEPTH = "queue_depth";
    private static final String REASON_MEMORY = "memory";
    private static final String REASON_CPU = "cpu";
    private static final String REASON_APPROACHING_LIMIT = "approaching_limit";
    private static final String REASON_UNSPECIFIED = "backpressure";

    private static final double NEAR_RESOURCE_RATIO = 0.8d;
    private static final int DEFAULT_NORMAL_PREFETCH = 32;
    private static final int DEFAULT_THROTTLED_PREFETCH = 1;

    private final BackpressureConfig config;
    private final LoadSampler loadSampler;
    private final LongSupplier clockMillis;
    private final Object lock = new Object();

    /** Window start guarded by {@link #lock}. One evaluation uses the value returned from the update. */
    private long overloadSinceMillis = -1L;
    private volatile BackpressureStatus lastStatus = BackpressureStatus.unavailable();

    /**
     * Creates a controller that reads the system clock.
     *
     * @param config thresholds; a default configuration is used when null
     * @param loadSampler host load source
     */
    public BackpressureController(BackpressureConfig config, LoadSampler loadSampler) {
        this(config, loadSampler, System::currentTimeMillis);
    }

    /**
     * Creates a controller that reads the supplied clock.
     *
     * @param config thresholds; a default configuration is used when null
     * @param loadSampler host load source
     * @param clockMillis epoch-millis supplier; the system clock is used when null
     */
    public BackpressureController(BackpressureConfig config, LoadSampler loadSampler, LongSupplier clockMillis) {
        this.config = config == null ? new BackpressureConfig() : config;
        this.loadSampler = Objects.requireNonNull(loadSampler, "loadSampler");
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
    }

    /**
     * Returns the thresholds used by this controller.
     *
     * @return backpressure configuration
     */
    public BackpressureConfig config() {
        return config;
    }

    /**
     * Returns the snapshot most recently stored by {@link #evaluate}.
     *
     * @return last evaluated status, or an unavailable snapshot before the first sample
     */
    public BackpressureStatus lastStatus() {
        return lastStatus;
    }

    /**
     * Recompute state from the latest running-agent count and local queue depth.
     *
     * @param runningAgents currently executing agent tasks on this runner
     * @param queueDepth local unconsumed depth of the subscription
     * @return snapshot after this sample
     */
    public BackpressureStatus evaluate(int runningAgents, int queueDepth) {
        long now = clockMillis.getAsLong();
        double memory = loadSampler.memoryUsageRatio();
        double cpu = loadSampler.cpuLoadRatio();
        BackpressureStatus status = computeStatus(runningAgents, queueDepth, memory, cpu, now);
        lastStatus = status;
        return status;
    }

    /**
     * Admit a newly delivered task or return the rejection error to send upstream.
     *
     * @param runningAgents currently executing agent tasks
     * @param queueDepth local unconsumed depth
     * @return empty when the task may run; otherwise the error to return
     */
    public Optional<BaseError> tryAdmit(int runningAgents, int queueDepth) {
        BackpressureStatus status = evaluate(runningAgents, queueDepth);
        if (status.state() != BackpressureState.REJECTING) {
            return Optional.empty();
        }
        return Optional.of(rejectError(status.reason()));
    }

    /**
     * Push pause/resume and prefetch onto a queue subscription using the latest snapshot.
     *
     * <p>The controller is shared by every adapter in this JVM, so {@link #lastStatus()} may already
     * describe another caller's load. Prefer {@link #evaluateAndApply(SubscriptionBase, int, int)}
     * or {@link #applyTo(SubscriptionBase, BackpressureStatus)} when the decision must match the
     * sample that was just taken for this subscription.</p>
     *
     * @param subscription subscription to control; ignored when null
     */
    public void applyTo(SubscriptionBase subscription) {
        applyTo(subscription, lastStatus);
    }

    /**
     * Push pause/resume and prefetch onto a queue subscription using the given snapshot.
     *
     * <p>The snapshot is used as-is; {@link #lastStatus()} is not consulted, so a concurrent
     * {@link #evaluate} from another adapter or a status probe cannot change the outcome.</p>
     *
     * @param subscription subscription to control; ignored when null
     * @param status snapshot to apply; ignored when null
     */
    public void applyTo(SubscriptionBase subscription, BackpressureStatus status) {
        if (subscription == null || status == null) {
            return;
        }
        subscription.setPrefetch(status.prefetch());
        if (status.isPaused()) {
            subscription.pause();
        } else {
            subscription.resume();
        }
    }

    /**
     * Sample the current load and immediately push that same snapshot to the subscription.
     *
     * <p>Equivalent to {@code applyTo(subscription, evaluate(runningAgents, queueDepth))}, but the
     * evaluated snapshot is captured locally so it cannot be replaced by a concurrent sample
     * before it is applied.</p>
     *
     * @param subscription subscription to control; ignored when null
     * @param runningAgents currently executing agent tasks on this runner
     * @param queueDepth local unconsumed depth of the subscription
     * @return snapshot that was applied
     */
    public BackpressureStatus evaluateAndApply(SubscriptionBase subscription, int runningAgents, int queueDepth) {
        BackpressureStatus status = evaluate(runningAgents, queueDepth);
        applyTo(subscription, status);
        return status;
    }

    /**
     * Builds the rejection error returned to an upstream caller.
     *
     * @param reason machine-readable cause; a generic reason is used when blank
     * @return error describing the rejection
     */
    public static BaseError rejectError(String reason) {
        String effectiveReason = reason == null || reason.isBlank() ? REASON_UNSPECIFIED : reason;
        return ErrorHelper.buildError(
                StatusCode.DIST_MESSAGE_QUEUE_BACKPRESSURE_REJECTED,
                "reason",
                effectiveReason);
    }

    private BackpressureStatus computeStatus(
            int runningAgents,
            int queueDepth,
            double memory,
            double cpu,
            long now) {
        Sample sample = new Sample(runningAgents, queueDepth, memory, cpu, now);
        if (!config.isEnabled()) {
            updateOverloadWindow(false, now);
            int prefetch = positiveOrDefault(config.getNormalPrefetch(), DEFAULT_NORMAL_PREFETCH);
            return snapshot(sample, BackpressureState.NORMAL, prefetch, false, "");
        }
        Decision decision = decide(sample);
        int prefetch = prefetchFor(decision.state());
        boolean isPaused = isConsumptionPaused(decision.state(), sample.runningAgents(), prefetch);
        return snapshot(sample, decision.state(), prefetch, isPaused, decision.reason());
    }

    private Decision decide(Sample sample) {
        Optional<String> hardReason = hardRejectReason(sample.runningAgents(), sample.queueDepth());
        boolean isMemoryOver = exceeded(sample.memory(), config.getMemoryUsageThreshold());
        boolean isCpuOver = exceeded(sample.cpu(), config.getCpuLoadThreshold());
        boolean isResourceOver = isMemoryOver || isCpuOver;
        long overloadSince = updateOverloadWindow(isResourceOver, sample.now());
        if (hardReason.isPresent()) {
            return new Decision(BackpressureState.REJECTING, hardReason.get());
        }
        if (isSustainedOverload(isResourceOver, sample.now(), overloadSince)) {
            return new Decision(BackpressureState.REJECTING, resourceReason(isMemoryOver));
        }
        if (isResourceOver) {
            return new Decision(BackpressureState.PAUSED, resourceReason(isMemoryOver));
        }
        if (isNearThreshold(sample)) {
            return new Decision(BackpressureState.THROTTLED, REASON_APPROACHING_LIMIT);
        }
        return new Decision(BackpressureState.NORMAL, "");
    }

    private Optional<String> hardRejectReason(int runningAgents, int queueDepth) {
        int maxAgents = config.getMaxParallelAgents();
        if (maxAgents > 0 && runningAgents >= maxAgents) {
            return Optional.of(REASON_MAX_PARALLEL_AGENTS);
        }
        int maxDepth = config.getMaxQueueDepth();
        if (maxDepth > 0 && queueDepth >= maxDepth) {
            return Optional.of(REASON_QUEUE_DEPTH);
        }
        return Optional.empty();
    }

    private boolean isSustainedOverload(boolean isResourceOver, long now, long overloadSince) {
        if (!isResourceOver || overloadSince < 0L) {
            return false;
        }
        long overloadedForMillis = now - overloadSince;
        long sustainedLimit = Math.max(0L, config.getSustainedOverloadMillis());
        return overloadedForMillis >= sustainedLimit;
    }

    private boolean isNearThreshold(Sample sample) {
        if (reachedCapacityRatio(config.getMaxParallelAgents(), sample.runningAgents())) {
            return true;
        }
        if (reachedCapacityRatio(config.getMaxQueueDepth(), sample.queueDepth())) {
            return true;
        }
        if (exceeded(sample.memory(), config.getMemoryUsageThreshold() * NEAR_RESOURCE_RATIO)) {
            return true;
        }
        return exceeded(sample.cpu(), config.getCpuLoadThreshold() * NEAR_RESOURCE_RATIO);
    }

    private static boolean reachedCapacityRatio(int limit, int current) {
        if (limit <= 0) {
            return false;
        }
        int trigger = (int) ((limit * 7L + 9L) / 10L);
        return current >= Math.max(1, trigger);
    }

    private static String resourceReason(boolean isMemoryOver) {
        return isMemoryOver ? REASON_MEMORY : REASON_CPU;
    }

    private int prefetchFor(BackpressureState state) {
        return switch (state) {
            case NORMAL -> positiveOrDefault(config.getNormalPrefetch(), DEFAULT_NORMAL_PREFETCH);
            case THROTTLED -> positiveOrDefault(config.getThrottledPrefetch(), DEFAULT_THROTTLED_PREFETCH);
            case PAUSED, REJECTING -> 0;
            default -> throw new IllegalStateException("non-exhaustive cases");
        };
    }

    private static boolean isConsumptionPaused(BackpressureState state, int runningAgents, int prefetch) {
        if (state == BackpressureState.PAUSED || state == BackpressureState.REJECTING) {
            return true;
        }
        return runningAgents >= prefetch;
    }

    private static BackpressureStatus snapshot(
            Sample sample,
            BackpressureState state,
            int prefetch,
            boolean isPaused,
            String reason) {
        return new BackpressureStatus(
                state,
                sample.runningAgents(),
                sample.queueDepth(),
                sample.memory(),
                sample.cpu(),
                prefetch,
                isPaused,
                reason,
                sample.now());
    }

    /**
     * Updates the shared overload window and returns the start this evaluation must use.
     *
     * <p>The sustained check reads that returned start, not the field again, so a concurrent
     * sample cannot change this decision. The disabled path closes the window here as well.</p>
     *
     * @param isResourceOver whether memory or CPU is above its threshold
     * @param now epoch millis of this sample
     * @return window start in epoch millis, or {@code -1} when the window is closed
     */
    private long updateOverloadWindow(boolean isResourceOver, long now) {
        synchronized (lock) {
            if (isResourceOver) {
                if (overloadSinceMillis < 0L) {
                    overloadSinceMillis = now;
                }
            } else {
                overloadSinceMillis = -1L;
            }
            return overloadSinceMillis;
        }
    }

    private static boolean exceeded(double value, double threshold) {
        return threshold > 0.0d && !Double.isNaN(value) && value >= threshold;
    }

    private static int positiveOrDefault(int value, int fallback) {
        return value > 0 ? value : fallback;
    }

    /**
     * One evaluate() sample, kept together so helpers stay within the parameter limit.
     *
     * @param runningAgents currently executing agent tasks
     * @param queueDepth local unconsumed depth
     * @param memory heap used / max
     * @param cpu process or system CPU ratio
     * @param now epoch millis of this sample
     */
    private record Sample(int runningAgents, int queueDepth, double memory, double cpu, long now) {
        // Groups one sample so helpers stay within five parameters.
    }

    /**
     * State and reason chosen for one sample.
     *
     * @param state consumption state
     * @param reason machine-readable cause; empty when healthy
     */
    private record Decision(BackpressureState state, String reason) {
        // Pairs the state with the reason chosen in the same branch.
    }
}
