/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.skills.repository;

import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.core.sysop.Cwd;
import com.openjiuwen.core.sysop.CwdState;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Bounded blocking I/O with the submitting application's filesystem and tenant context. */
final class RemoteSkillIo {
    private static final ThreadPoolExecutor IO = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), task -> {
                Thread thread = new Thread(null, task, "remote-skill-io", 0, false);
                thread.setDaemon(true);
                thread.setUncaughtExceptionHandler((worker, error) ->
                        Loggers.AGENT.error("Unexpected failure in {}", worker.getName(), error));
                return thread;
            });

    private RemoteSkillIo() {
    }

    static Executor contextExecutor() {
        CwdState state = Cwd.getState();
        CwdState captured = new CwdState(state.getCwd(), state.getOriginalCwd(), state.getProjectRoot(),
                state.getWorkspace(), state.getTeamWorkspace());
        String root = Cwd.getTenantRoot();
        TenantContext tenant = TenantContextHolder.getCurrentTenant();
        return task -> IO.execute(() -> {
            try {
                Cwd.setState(captured);
                Cwd.setTenantRoot(root);
                TenantContextHolder.setCurrentTenant(tenant);
                task.run();
            } finally {
                Cwd.clear();
                TenantContextHolder.clearCurrentTenant();
            }
        });
    }
}
