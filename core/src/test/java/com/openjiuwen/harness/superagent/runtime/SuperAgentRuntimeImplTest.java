/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.runtime;

import com.openjiuwen.harness.superagent.api.SuperAgentConfig;
import com.openjiuwen.harness.superagent.api.SuperAgentEvent;
import com.openjiuwen.harness.superagent.api.SuperAgentState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SuperAgentRuntimeImplTest {

    @TempDir
    Path tempDir;

    @Test
    void startMovesRuntimeToRunningAndStopReleasesResources() {
        SuperAgentRuntimeImpl runtime = new SuperAgentRuntimeImpl(config());
        assertThat(runtime.state()).isEqualTo(SuperAgentState.CREATED);

        runtime.start();
        assertThat(runtime.state()).isEqualTo(SuperAgentState.RUNNING);
        assertThat(runtime.executor()).isNotNull();

        runtime.stop();
        assertThat(runtime.state()).isEqualTo(SuperAgentState.STOPPED);
    }

    @Test
    void startIsIdempotent() {
        SuperAgentRuntimeImpl runtime = new SuperAgentRuntimeImpl(config());
        runtime.start();
        runtime.start();

        assertThat(runtime.state()).isEqualTo(SuperAgentState.RUNNING);
        runtime.stop();
    }

    @Test
    void stopBeforeStartIsSafe() {
        SuperAgentRuntimeImpl runtime = new SuperAgentRuntimeImpl(config());
        runtime.stop();

        assertThat(runtime.state()).isEqualTo(SuperAgentState.STOPPED);
    }

    @Test
    void listenersReceiveLifecycleEvents() {
        SuperAgentRuntimeImpl runtime = new SuperAgentRuntimeImpl(config());
        List<SuperAgentEvent> events = new ArrayList<>();
        runtime.addEventListener(events::add);

        runtime.start();
        runtime.stop();

        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isInstanceOf(SuperAgentEvent.Started.class);
        assertThat(events.get(1)).isInstanceOf(SuperAgentEvent.Stopped.class);
    }

    @Test
    void brokenListenerDoesNotBreakLifecycle() {
        SuperAgentRuntimeImpl runtime = new SuperAgentRuntimeImpl(config());
        runtime.addEventListener(event -> {
            throw new IllegalStateException("listener failure");
        });
        List<SuperAgentEvent> events = new ArrayList<>();
        runtime.addEventListener(events::add);

        runtime.start();
        runtime.stop();

        assertThat(runtime.state()).isEqualTo(SuperAgentState.STOPPED);
        assertThat(events).hasSize(2);
    }

    @Test
    void configRejectsMissingDataDir() {
        assertThatThrownBy(() -> SuperAgentConfig.builder().build())
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void configRejectsNonPositiveLimits() {
        assertThatThrownBy(() -> configBuilder().maxWorkers(0).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> configBuilder().maxBackgroundTasks(0).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    private SuperAgentConfig config() {
        return configBuilder().build();
    }

    private SuperAgentConfig.Builder configBuilder() {
        return SuperAgentConfig.builder().dataDir(tempDir);
    }
}
