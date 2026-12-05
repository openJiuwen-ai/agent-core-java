/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.rails;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.sysop.Cwd;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Binds the worker workspace to the current loop thread.
 *
 * <p>Agent loops may run on pooled threads that never inherit the request
 * thread's working directory. Re-binding at every iteration boundary keeps
 * shell and file tools inside the intended workspace.</p>
 *
 * @since 0.1.17
 */
public final class WorkspaceRail extends AgentRail {

    /** Rail priority: runs before business rails so tools see the binding. */
    public static final int RAIL_PRIORITY = 200;

    private final String workspace;

    public WorkspaceRail(Path workspace) {
        this.workspace = normalize(workspace);
        setPriority(RAIL_PRIORITY);
    }

    public String workspace() {
        return workspace;
    }

    @Override
    public void beforeInvoke(AgentCallbackContext context) {
        bindWorkspace();
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        bindWorkspace();
    }

    @Override
    public void beforeToolCall(AgentCallbackContext context) {
        bindWorkspace();
    }

    /**
     * Bind the workspace to the calling thread.
     *
     * <p>Public so hosts can bind explicitly before invoking an agent on a
     * dedicated thread; the rail hooks call the same method.</p>
     */
    public void bindWorkspace() {
        Cwd.initCwd(workspace, workspace, workspace, null);
        Cwd.setTenantRoot(workspace);
    }

    private static String normalize(Path workspace) {
        Objects.requireNonNull(workspace, "workspace must not be null");
        if (!workspace.isAbsolute()) {
            throw new IllegalArgumentException("workspace must be an absolute path");
        }
        if (Files.isSymbolicLink(workspace)) {
            throw new IllegalArgumentException("workspace must not be a symbolic link");
        }
        if (!Files.isDirectory(workspace, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("workspace must be an existing directory");
        }
        try {
            return workspace.toRealPath().toString();
        } catch (IOException error) {
            throw new IllegalArgumentException("workspace cannot be resolved", error);
        }
    }
}
