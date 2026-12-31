/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.rails;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.sysop.Cwd;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceRailTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void clearCwd() {
        Cwd.clear();
    }

    @Test
    void toolCallBindsWorkspaceToCurrentThread() {
        WorkspaceRail rail = new WorkspaceRail(tempDir);
        AgentCallbackContext context = new AgentCallbackContext();

        rail.beforeToolCall(context);

        assertThat(Cwd.getCwd()).isEqualTo(rail.workspace());
        assertThat(Cwd.getWorkspace()).isEqualTo(rail.workspace());
        assertThat(Cwd.getTenantRoot()).isEqualTo(rail.workspace());
    }

    @Test
    void modelCallRebindsAfterAnotherThreadChangedCwd() {
        WorkspaceRail rail = new WorkspaceRail(tempDir);
        AgentCallbackContext context = new AgentCallbackContext();

        Cwd.setCwd(System.getProperty("java.io.tmpdir"));
        rail.beforeModelCall(context);

        assertThat(Cwd.getCwd()).isEqualTo(rail.workspace());
    }

    @Test
    void invokeBindsWorkspace() {
        WorkspaceRail rail = new WorkspaceRail(tempDir);

        rail.beforeInvoke(new AgentCallbackContext());

        assertThat(Cwd.getCwd()).isEqualTo(rail.workspace());
    }

    @Test
    void relativeWorkspaceIsRejected() {
        assertThatThrownBy(() -> new WorkspaceRail(Path.of("relative-dir")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("absolute");
    }

    @Test
    void missingWorkspaceIsRejected() {
        Path missing = tempDir.resolve("missing");

        assertThatThrownBy(() -> new WorkspaceRail(missing))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("existing directory");
    }

    @Test
    void railPriorityIsAboveBusinessRails() {
        WorkspaceRail rail = new WorkspaceRail(tempDir);

        assertThat(rail.getPriority()).isEqualTo(WorkspaceRail.RAIL_PRIORITY);
        assertThat(rail.getPriority()).isGreaterThan(100);
    }
}
