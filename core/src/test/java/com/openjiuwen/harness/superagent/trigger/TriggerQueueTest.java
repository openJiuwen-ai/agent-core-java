/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TriggerQueueTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");

    @Test
    void drainOnEmptyQueueReturnsEmptyList() {
        TriggerQueue queue = new TriggerQueue();

        assertThat(queue.drain()).isEmpty();
    }

    @Test
    void drainsInLanePriorityOrder() {
        TriggerQueue queue = new TriggerQueue();
        queue.offer(TriggerQueue.Lane.PROGRESS, trigger("progress"));
        queue.offer(TriggerQueue.Lane.ENV_EVENT, trigger("env"));
        queue.offer(TriggerQueue.Lane.DECISION_CONFLICT, trigger("conflict"));
        queue.offer(TriggerQueue.Lane.WORKER_REPORT, trigger("worker"));
        queue.offer(TriggerQueue.Lane.USER_DIRECT, trigger("user"));

        assertThat(queue.drain()).extracting(Trigger::triggerId)
                .containsExactly("user", "worker", "conflict", "env", "progress");
    }

    @Test
    void preservesInsertionOrderWithinLane() {
        TriggerQueue queue = new TriggerQueue();
        queue.offer(TriggerQueue.Lane.ENV_EVENT, trigger("env-1"));
        queue.offer(TriggerQueue.Lane.ENV_EVENT, trigger("env-2"));
        queue.offer(TriggerQueue.Lane.ENV_EVENT, trigger("env-3"));

        assertThat(queue.drain()).extracting(Trigger::triggerId)
                .containsExactly("env-1", "env-2", "env-3");
    }

    @Test
    void limitsEachDrainToBatchSize() {
        TriggerQueue queue = new TriggerQueue(2);
        for (int index = 0; index < 5; index++) {
            queue.offer(TriggerQueue.Lane.USER_DIRECT, trigger("user-" + index));
        }

        assertThat(queue.drain()).extracting(Trigger::triggerId).containsExactly("user-0", "user-1");
        assertThat(queue.size()).isEqualTo(3);
    }

    @Test
    void defaultBatchSizeIsTwenty() {
        TriggerQueue queue = new TriggerQueue();
        for (int index = 0; index < 25; index++) {
            queue.offer(TriggerQueue.Lane.USER_DIRECT, trigger("user-" + index));
        }

        assertThat(queue.drain()).hasSize(20);
        assertThat(queue.size()).isEqualTo(5);
    }

    @Test
    void rejectsNonPositiveBatchSize() {
        assertThatThrownBy(() -> new TriggerQueue(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxBatch");
        assertThatThrownBy(() -> new TriggerQueue(-3))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxBatch");
    }

    @Test
    void reportsSizeAndEmptiness() {
        TriggerQueue queue = new TriggerQueue();

        assertThat(queue.isEmpty()).isTrue();

        queue.offer(TriggerQueue.Lane.USER_DIRECT, trigger("user-1"));

        assertThat(queue.isEmpty()).isFalse();
        assertThat(queue.size()).isEqualTo(1);
    }

    private static Trigger trigger(String id) {
        return new Trigger(id, "im.feishu", TriggerKind.IM_MESSAGE, NOW,
                new Trigger.ThreadRef("im", "thread-9", false),
                new Trigger.Actor("alice", "Alice", false),
                List.of(Trigger.ContentPart.text("hello")),
                Map.of(),
                new Trigger.Provenance(TrustLevel.TRUSTED_OWNER, "ws", List.of(), null),
                id);
    }
}
