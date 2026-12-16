/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SuperAgentConfigTest {

    @TempDir
    Path dataDir;

    @Test
    void builderAppliesDocumentedDefaults() {
        SuperAgentConfig config = SuperAgentConfig.builder().dataDir(dataDir).build();

        assertThat(config.dataDir()).isEqualTo(dataDir);
        assertThat(config.maxWorkers()).isEqualTo(SuperAgentConfig.DEFAULT_MAX_WORKERS);
        assertThat(config.maxBackgroundTasks()).isEqualTo(SuperAgentConfig.DEFAULT_MAX_BACKGROUND_TASKS);
        assertThat(config.backgroundTimeout()).isEqualTo(SuperAgentConfig.DEFAULT_BACKGROUND_TIMEOUT);
        assertThat(config.isAsynchronousToolsEnabled()).isTrue();
        assertThat(config.stateStoreType()).isEqualTo(SuperAgentConfig.StateStoreType.FILE);
    }

    @Test
    void publishedDefaultsKeepTheirDocumentedValues() {
        assertThat(SuperAgentConfig.DEFAULT_MAX_WORKERS).isEqualTo(8);
        assertThat(SuperAgentConfig.DEFAULT_MAX_BACKGROUND_TASKS).isEqualTo(4);
        assertThat(SuperAgentConfig.DEFAULT_BACKGROUND_TIMEOUT).isEqualTo(Duration.ofSeconds(600));
    }

    @Test
    void builderKeepsEveryExplicitValue() {
        SuperAgentConfig config = SuperAgentConfig.builder()
                .dataDir(dataDir)
                .maxWorkers(3)
                .maxBackgroundTasks(2)
                .backgroundTimeout(Duration.ofSeconds(45))
                .asynchronousToolsEnabled(false)
                .stateStoreType(SuperAgentConfig.StateStoreType.REDIS)
                .build();

        assertThat(config.maxWorkers()).isEqualTo(3);
        assertThat(config.maxBackgroundTasks()).isEqualTo(2);
        assertThat(config.backgroundTimeout()).isEqualTo(Duration.ofSeconds(45));
        assertThat(config.isAsynchronousToolsEnabled()).isFalse();
        assertThat(config.stateStoreType()).isEqualTo(SuperAgentConfig.StateStoreType.REDIS);
    }

    @Test
    void buildRejectsMissingDataDir() {
        assertThatThrownBy(() -> SuperAgentConfig.builder().build())
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("dataDir");
    }

    @Test
    void buildRejectsNonPositiveWorkerLimits() {
        assertThatThrownBy(() -> SuperAgentConfig.builder().dataDir(dataDir).maxWorkers(0).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxWorkers");
        assertThatThrownBy(() -> SuperAgentConfig.builder().dataDir(dataDir).maxWorkers(-1).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxWorkers");
        assertThatThrownBy(() -> SuperAgentConfig.builder().dataDir(dataDir).maxBackgroundTasks(0).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxBackgroundTasks");
        assertThatThrownBy(() -> SuperAgentConfig.builder().dataDir(dataDir).maxBackgroundTasks(-2).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxBackgroundTasks");
    }

    @Test
    void buildRejectsNonPositiveBackgroundTimeout() {
        assertThatThrownBy(() -> SuperAgentConfig.builder().dataDir(dataDir).backgroundTimeout(null).build())
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("backgroundTimeout");
        assertThatThrownBy(() -> SuperAgentConfig.builder().dataDir(dataDir)
                .backgroundTimeout(Duration.ZERO).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("backgroundTimeout");
        assertThatThrownBy(() -> SuperAgentConfig.builder().dataDir(dataDir)
                .backgroundTimeout(Duration.ofSeconds(-1)).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("backgroundTimeout");
    }

    @Test
    void buildRejectsMissingStateStoreType() {
        assertThatThrownBy(() -> SuperAgentConfig.builder().dataDir(dataDir).stateStoreType(null).build())
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("stateStoreType");
    }

    @Test
    void stateStoreTypeDeclaresSupportedBackends() {
        assertThat(SuperAgentConfig.StateStoreType.values())
                .containsExactly(SuperAgentConfig.StateStoreType.FILE, SuperAgentConfig.StateStoreType.REDIS);
        assertThat(SuperAgentConfig.StateStoreType.valueOf("REDIS"))
                .isEqualTo(SuperAgentConfig.StateStoreType.REDIS);
    }
}
