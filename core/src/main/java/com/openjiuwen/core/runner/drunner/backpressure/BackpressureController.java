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

    private final BackpressureConfig config;
    private final LoadSampler loadSampler;
    private final LongSupplier clockMillis;
    private final Object lock = new Object();

    private long overloadSinceMillis = -1L;
    private volatile BackpressureStatus lastStatus = BackpressureStatus.unavailable();

    public BackpressureController(BackpressureConfig config, LoadSampler loadSampler) {
        this(config, loadSampler, System::currentTimeMillis);
    }

    public BackpressureController(BackpressureConfig config, LoadSampler loadSampler, LongSupplier clockMillis) {
        this.config = config == null ? new BackpressureConfig() : config;
        this.loadSampler = Objects.requireNonNull(loadSampler, "loadSampler");
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
    }

    public BackpressureConfig config() {
        return config;
    }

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
        if (status.paused()) {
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

    public static BaseError rejectError(String reason) {
        String effectiveReason = reason == null || reason.isBlank() ? "backpressure" : reason;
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
        if (!config.isEnabled()) {
            overloadSinceMillis = -1L;
            return new BackpressureStatus(
                    BackpressureState.NORMAL,
                    runningAgents,
                    queueDepth,
                    memory,
                    cpu,
                    positiveOrDefault(config.getNormalPrefetch(), 32),
                    false,
                    "",
                    now);
        }

        String hardReason = hardRejectReason(runningAgents, queueDepth);
        boolean memoryOver = exceeded(memory, config.getMemoryUsageThreshold());
        boolean cpuOver = exceeded(cpu, config.getCpuLoadThreshold());
        boolean resourceOver = memoryOver || cpuOver;
        updateOverloadWindow(resourceOver, now);
        boolean sustained = resourceOver
                && overloadSinceMillis >= 0L
                && now - overloadSinceMillis >= Math.max(0L, config.getSustainedOverloadMillis());

        String reason = hardReason;
        BackpressureState state;
        if (hardReason != null) {
            state = BackpressureState.REJECTING;
        } else if (sustained) {
            state = BackpressureState.REJECTING;
            reason = memoryOver ? REASON_MEMORY : REASON_CPU;
        } else if (resourceOver) {
            state = BackpressureState.PAUSED;
            reason = memoryOver ? REASON_MEMORY : REASON_CPU;
        } else if (nearThreshold(runningAgents, queueDepth, memory, cpu)) {
            state = BackpressureState.THROTTLED;
            reason = "approaching_limit";
        } else {
            state = BackpressureState.NORMAL;
            reason = "";
        }

        int prefetch = prefetchFor(state);
        boolean paused = state == BackpressureState.PAUSED
                || state == BackpressureState.REJECTING
                || runningAgents >= prefetch;
        return new BackpressureStatus(
                state,
                runningAgents,
                queueDepth,
                memory,
                cpu,
                prefetch,
                paused,
                reason,
                now);
    }

    private String hardRejectReason(int runningAgents, int queueDepth) {
        int maxAgents = config.getMaxParallelAgents();
        if (maxAgents > 0 && runningAgents >= maxAgents) {
            return REASON_MAX_PARALLEL_AGENTS;
        }
        int maxDepth = config.getMaxQueueDepth();
        if (maxDepth > 0 && queueDepth >= maxDepth) {
            return REASON_QUEUE_DEPTH;
        }
        return null;
    }

    private boolean nearThreshold(int runningAgents, int queueDepth, double memory, double cpu) {
        int maxAgents = config.getMaxParallelAgents();
        if (maxAgents > 0 && runningAgents >= Math.max(1, (int) Math.ceil(maxAgents * 0.7d))) {
            return true;
        }
        int maxDepth = config.getMaxQueueDepth();
        if (maxDepth > 0 && queueDepth >= Math.max(1, (int) Math.ceil(maxDepth * 0.7d))) {
            return true;
        }
        if (exceeded(memory, config.getMemoryUsageThreshold() * 0.8d)) {
            return true;
        }
        return exceeded(cpu, config.getCpuLoadThreshold() * 0.8d);
    }

    private int prefetchFor(BackpressureState state) {
        return switch (state) {
            case NORMAL -> positiveOrDefault(config.getNormalPrefetch(), 32);
            case THROTTLED -> positiveOrDefault(config.getThrottledPrefetch(), 1);
            case PAUSED, REJECTING -> 0;
        };
    }

    private void updateOverloadWindow(boolean resourceOver, long now) {
        synchronized (lock) {
            if (resourceOver) {
                if (overloadSinceMillis < 0L) {
                    overloadSinceMillis = now;
                }
            } else {
                overloadSinceMillis = -1L;
            }
        }
    }

    private static boolean exceeded(double value, double threshold) {
        return threshold > 0.0d && !Double.isNaN(value) && value >= threshold;
    }

    private static int positiveOrDefault(int value, int fallback) {
        return value > 0 ? value : fallback;
    }
}
