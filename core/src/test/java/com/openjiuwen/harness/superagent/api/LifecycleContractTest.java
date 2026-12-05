/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class LifecycleContractTest {

    private static final Instant NOW = Instant.parse("2026-11-20T10:00:00Z");

    @Test
    void startedAndStoppedCarryOccurrenceTime() {
        assertThat(new SuperAgentEvent.Started(NOW).occurredAt()).isEqualTo(NOW);
        assertThat(new SuperAgentEvent.Stopped(NOW).occurredAt()).isEqualTo(NOW);
    }

    @Test
    void failedEventCarriesCategoryAndMessage() {
        SuperAgentEvent.Failed failed =
                new SuperAgentEvent.Failed(NOW, "CONFIG_INVALID", "dataDir is missing");

        assertThat(failed.occurredAt()).isEqualTo(NOW);
        assertThat(failed.reason()).isEqualTo("CONFIG_INVALID");
        assertThat(failed.message()).isEqualTo("dataDir is missing");
    }

    @Test
    void backgroundResultCarriesWorkerHandleAndStatus() {
        SuperAgentEvent.BackgroundResult result =
                new SuperAgentEvent.BackgroundResult(NOW, "w-1", "bg-7", "SUCCEEDED");

        assertThat(result).isInstanceOf(SuperAgentEvent.class);
        assertThat(result.occurredAt()).isEqualTo(NOW);
        assertThat(result.workerId()).isEqualTo("w-1");
        assertThat(result.handleId()).isEqualTo("bg-7");
        assertThat(result.status()).isEqualTo("SUCCEEDED");
    }

    @Test
    void eventTypesAreSealedToKnownNotifications() {
        assertThat(SuperAgentEvent.class.isSealed()).isTrue();
        assertThat(SuperAgentEvent.class.getPermittedSubclasses()).containsExactlyInAnyOrder(
                SuperAgentEvent.Started.class,
                SuperAgentEvent.Stopped.class,
                SuperAgentEvent.Failed.class,
                SuperAgentEvent.BackgroundResult.class);
    }

    @Test
    void closeDelegatesToStop() {
        StopCountingRuntime runtime = new StopCountingRuntime();

        runtime.close();

        assertThat(runtime.stopCalls).isEqualTo(1);
        assertThat(runtime.state()).isEqualTo(SuperAgentState.CREATED);
    }

    @Test
    void tryWithResourcesStopsRuntime() {
        StopCountingRuntime runtime = new StopCountingRuntime();

        try (StopCountingRuntime resource = runtime) {
            assertThat(resource.stopCalls).isZero();
        }

        assertThat(runtime.stopCalls).isEqualTo(1);
    }

    @Test
    void runtimeIsAutoCloseableAndStateEnumIsStable() {
        assertThat(AutoCloseable.class).isAssignableFrom(SuperAgentRuntime.class);
        assertThat(SuperAgentState.values()).containsExactly(
                SuperAgentState.CREATED,
                SuperAgentState.RUNNING,
                SuperAgentState.STOPPING,
                SuperAgentState.STOPPED,
                SuperAgentState.FAILED);
        assertThat(SuperAgentState.valueOf("FAILED")).isEqualTo(SuperAgentState.FAILED);
    }

    private static final class StopCountingRuntime implements SuperAgentRuntime {

        private int stopCalls;

        @Override
        public void start() {
        }

        @Override
        public void stop() {
            stopCalls++;
        }

        @Override
        public SuperAgentState state() {
            return SuperAgentState.CREATED;
        }

        @Override
        public void addEventListener(Consumer<SuperAgentEvent> listener) {
        }
    }
}
