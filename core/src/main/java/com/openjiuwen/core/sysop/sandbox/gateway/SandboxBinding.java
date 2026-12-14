/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.gateway;

import com.openjiuwen.core.common.logging.LoggingUtils;
import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/** Ownership and active calls for one isolation key. All mutations are guarded by the gateway store. */
final class SandboxBinding {
    private final Owner owner;
    final String onStop;
    final Integer idleTtl;
    private int active;
    private CompletableFuture<Void> drained;

    SandboxBinding(String key, SandboxGatewayConfig config, Owner context) {
        SandboxLauncherConfig launcher = config.getLauncherConfig();
        owner = sessionOwner(key, config.getIsolation(), launcher, context);
        idleTtl = launcher.getIdleTtlSeconds();
        // A configured physical ID may be shared by multiple sessions or owned by the deployer.
        Object configured = launcher.getExtraParams() == null ? null : launcher.getExtraParams().get("sandbox_id");
        String external = "jiuwenbox".equals(launcher.getSandboxType()) ? System.getenv("JIUWENBOX_SANDBOX_ID") : null;
        boolean pinned = configured instanceof String id && !id.isBlank() || external != null && !external.isBlank();
        String policy = launcher.getOnStop();
        onStop = pinned ? "keep" : policy == null ? "delete" : policy.trim().toLowerCase(Locale.ROOT);
    }

    private static Owner sessionOwner(String key, SandboxIsolationConfig isolation,
            SandboxLauncherConfig launcher, Owner context) {
        if (!"jiuwenbox".equals(launcher.getSandboxType()) || !"pre_deploy".equals(launcher.getLauncherType())
                || isolation != null && isolation.getContainerScope() != ContainerScope.SESSION) {
            return null;
        }
        String session = context.sessionId();
        if (session == null || session.isBlank()) {
            return null;
        }
        String template = SysOperation.generateIsolationKeyTemplate(isolation == null ? null : isolation.getPrefix(),
                ContainerScope.SESSION, null, launcher.getLauncherType(), launcher.getSandboxType());
        return template.replace(SysOperation.TEMPLATE_SESSION_PLACEHOLDER, session).equals(key)
                ? context : null;
    }

    boolean belongsTo(Owner session) {
        return session.equals(owner);
    }

    void acquire() {
        active++;
    }

    boolean busy() {
        return active > 0;
    }

    CompletableFuture<Void> whenIdle() {
        if (drained == null) {
            drained = new CompletableFuture<>();
        }
        return drained;
    }

    CompletableFuture<Void> relinquish() {
        if (--active != 0) {
            return null;
        }
        CompletableFuture<Void> waiting = drained;
        drained = null;
        return waiting;
    }

    record Owner(String tenantId, String sessionId) {
        static Owner capture() {
            return current(LoggingUtils.getSessionId());
        }

        static Owner current(String sessionId) {
            TenantContext tenant = TenantContextHolder.getCurrentTenant();
            return new Owner(tenant == null ? null : tenant.getTenantId(), sessionId);
        }
    }
}
