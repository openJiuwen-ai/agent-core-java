/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.runner.drunner;

import com.openjiuwen.core.runner.BackpressureConfig;
import com.openjiuwen.core.runner.DistributedConfig;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.runner.drunner.backpressure.BackpressureController;
import com.openjiuwen.core.runner.drunner.backpressure.BackpressureStatus;
import com.openjiuwen.core.runner.drunner.backpressure.RuntimeLoadSampler;
import com.openjiuwen.core.runner.drunner.dmessage_queue.MessageQueueFactory;
import com.openjiuwen.core.runner.drunner.dmessage_queue.dsubscription.ReplyTopicSubscription;
import com.openjiuwen.core.runner.mq.MessageQueueBase;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lightweight runtime holder for distributed-runner components.
 * 
 * @since 0.1.7
 */
public final class DistributedRunner {
    private static final AtomicReference<MessageQueueBase> MQ = new AtomicReference<>();

    /**
     * AtomicReference<>.
     * 
     * @since 0.1.7
     */
    private static final AtomicReference<ReplyTopicSubscription> REPLY_SUBSCRIPTION = new AtomicReference<>();

    /**
     * Backpressure controller for MQ consumption.
     *
     * @since 0.1.18
     */
    private static final AtomicReference<BackpressureController> BACKPRESSURE = new AtomicReference<>();

    /**
     * DistributedRunner.
     * 
     * @since 0.1.7
     */
    private DistributedRunner() {
    }

    /**
     * ensureStarted.
     * 
     * @since 0.1.7
     */
    public static synchronized void ensureStarted() {
        if (MQ.get() != null && REPLY_SUBSCRIPTION.get() != null) {
            ensureBackpressureController();
            return;
        }
        MessageQueueBase messageQueue =
            MessageQueueFactory.create(RunnerConfig.getRunnerConfig().getDistributedConfig().getMessageQueueConfig());
        messageQueue.start();
        MQ.set(messageQueue);

        ReplyTopicSubscription replyTopicSubscription = new ReplyTopicSubscription(messageQueue, replyTopic());
        replyTopicSubscription.activate();
        REPLY_SUBSCRIPTION.set(replyTopicSubscription);
        ensureBackpressureController();
    }

    private static void ensureBackpressureController() {
        if (BACKPRESSURE.get() != null) {
            return;
        }
        DistributedConfig distributedConfig = RunnerConfig.getRunnerConfig().getDistributedConfig();
        BackpressureConfig backpressureConfig =
                distributedConfig == null ? new BackpressureConfig() : distributedConfig.getBackpressureConfig();
        BACKPRESSURE.set(new BackpressureController(backpressureConfig, new RuntimeLoadSampler()));
    }

    /**
     * messageQueue.
     * 
     * @return the result
     * @since 0.1.7
     */
    public static MessageQueueBase messageQueue() {
        ensureStarted();
        return MQ.get();
    }

    /**
     * replySubscription.
     * 
     * @return the result
     * @since 0.1.7
     */
    public static ReplyTopicSubscription replySubscription() {
        ensureStarted();
        return REPLY_SUBSCRIPTION.get();
    }

    /**
     * shutdown.
     * 
     * @since 0.1.7
     */
    public static synchronized void shutdown() {
        ReplyTopicSubscription replyTopicSubscription = REPLY_SUBSCRIPTION.getAndSet(null);
        if (replyTopicSubscription != null) {
            replyTopicSubscription.deactivate();
        }
        MessageQueueBase messageQueue = MQ.getAndSet(null);
        if (messageQueue != null) {
            messageQueue.stop();
        }
        BACKPRESSURE.set(null);
    }

    /**
     * Shared backpressure controller, or {@code null} when the runner is stopped.
     *
     * @return controller instance
     * @since 0.1.18
     */
    public static BackpressureController backpressureController() {
        return BACKPRESSURE.get();
    }

    /**
     * Health/status payload including the last backpressure snapshot.
     *
     * <p>The counters stay in the signature for existing callers and are not applied.
     * A probe must not call {@link BackpressureController#evaluate}, replace
     * {@link BackpressureController#lastStatus()}, or move the sustained-overload window.
     * Sampling stays on admission and {@code evaluateAndApply}.</p>
     *
     * @param runningAgents unused, kept for existing callers; not sampled
     * @param queueDepth unused, kept for existing callers; not sampled
     * @return status map
     * @since 0.1.18
     */
    public static Map<String, Object> status(int runningAgents, int queueDepth) {
        return healthFromLastSnapshot();
    }

    /**
     * Health/status payload using the last sampled backpressure snapshot.
     *
     * <p>When the runner has no controller the backpressure section is unavailable.
     * Otherwise it is {@code lastStatus().toMap()} and is not recomputed.</p>
     *
     * @return status map
     * @since 0.1.18
     */
    public static Map<String, Object> status() {
        return healthFromLastSnapshot();
    }

    private static Map<String, Object> healthFromLastSnapshot() {
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("started", MQ.get() != null);
        health.put("instance_id", RunnerConfig.getRunnerConfig().getInstanceId());
        BackpressureController controller = BACKPRESSURE.get();
        BackpressureStatus snapshot = controller == null
                ? BackpressureStatus.unavailable()
                : controller.lastStatus();
        health.put("backpressure", snapshot.toMap());
        return health;
    }

    /**
     * replyTopic.
     * 
     * @return the result
     * @since 0.1.7
     */
    public static String replyTopic() {
        RunnerConfig config = RunnerConfig.getRunnerConfig();
        return config.replyTopicTemplate().replace("{instance_id}", config.getInstanceId());
    }

    /**
     * agentTopic.
     * 
     * @param agentId agentId
     * @param version version
     * @return the result
     * @since 0.1.7
     */
    public static String agentTopic(String agentId, String version) {
        RunnerConfig config = RunnerConfig.getRunnerConfig();
        return config.agentTopicTemplate().replace("{agent_id}", agentId != null ? agentId : "").replace("{version}",
                version != null ? version : "");
    }
}
