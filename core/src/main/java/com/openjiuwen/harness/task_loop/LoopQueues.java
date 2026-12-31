/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.task_loop;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Mirrors Python's {@code LoopQueues} in
 * {@code openjiuwen/harness/task_loop/loop_queues.py}.
 */
public final class LoopQueues {

    private final Queue<String> steering;
    private final Queue<String> followUp;
    private final Queue<String> followUpOrigins;
    private final Queue<Object> input;
    private final Queue<Object> output;

    public LoopQueues() {
        this.steering = new ConcurrentLinkedQueue<>();
        this.followUp = new ConcurrentLinkedQueue<>();
        this.followUpOrigins = new ConcurrentLinkedQueue<>();
        this.input = new ConcurrentLinkedQueue<>();
        this.output = new ConcurrentLinkedQueue<>();
    }

    public Queue<String> steering() {
        return steering;
    }

    public Queue<String> followUp() {
        return followUp;
    }

    public Queue<Object> input() {
        return input;
    }

    public Queue<Object> output() {
        return output;
    }

    public void pushSteer(String msg) {
        steering.add(msg);
    }

    public void pushFollowUp(String msg) {
        pushFollowUp(msg, null);
    }

    /**
     * Atomically drains follow-up messages together with their parallel origin tags.
     *
     * @return snapshot of follow-up texts and origins with stable pairing
     */
    public synchronized FollowUpSnapshot drainFollowUpSnapshot() {
        List<String> messages = drain(followUp);
        return new FollowUpSnapshot(messages, normalizeOrigins(drain(followUpOrigins)));
    }

    /**
     * Enqueue a follow-up message together with its message-origin tag.
     *
     * @param msg follow-up message text
     * @param origin origin constant, or {@code null} for genuine user input
     */
    public synchronized void pushFollowUp(String msg, String origin) {
        followUp.add(msg);
        followUpOrigins.add(origin == null ? "" : origin);
    }

    public boolean hasFollowUp() {
        return !followUp.isEmpty();
    }

    public List<String> drainSteering() {
        return drain(steering);
    }

    /**
     * Drains queued follow-up messages and clears their paired origin tags.
     *
     * @return drained follow-up messages in enqueue order
     */
    public synchronized List<String> drainFollowUp() {
        drain(followUpOrigins);
        return drain(followUp);
    }

    /**
     * Paired follow-up messages and their message-origin tags.
     *
     * @param messages follow-up texts
     * @param origins parallel origin values, {@code null} entry means genuine user input
     */
    public record FollowUpSnapshot(List<String> messages, List<String> origins) {
    }

    private static List<String> normalizeOrigins(List<String> origins) {
        List<String> normalized = new ArrayList<>(origins.size());
        for (String origin : origins) {
            normalized.add(origin == null || origin.isEmpty() ? null : origin);
        }
        return normalized;
    }

    private static List<String> drain(Queue<String> queue) {
        List<String> messages = new ArrayList<>();
        String next;
        while ((next = queue.poll()) != null) {
            messages.add(next);
        }
        return messages;
    }
}
