/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.skills;

import com.openjiuwen.core.multitenant.TenantContext;

/**
 * Identity context passed to {@link SkillAccessFilter} when the rail decides
 * whether a skill is visible.
 *
 * <p>The rail assembles this context from the thread-local holders bound by the
 * host application: {@link com.openjiuwen.core.multitenant.TenantContextHolder}
 * for the tenant and {@link com.openjiuwen.core.session.SessionContextHolder}
 * for the executing session. Fields may be {@code null} — the host decides
 * which holders it maintains.</p>
 *
 * <p>{@link #NONE} is used when neither holder is bound to the calling thread,
 * which happens on detached unit tests and on internal worker threads that
 * install remote skills. A filter that denies skills on {@link #NONE} also
 * blocks remote skill installation; see
 * {@link SkillAccessFilter#canAccess(SkillAccessContext, SkillDescriptor)}.</p>
 *
 * @param tenant tenant context bound to the calling thread, or {@code null}
 * @param session executing session bound to the calling thread, or {@code null}
 * @since 0.1.19
 */
public record SkillAccessContext(TenantContext tenant, Object session) {

    /** Context used when no tenant or session is bound to the calling thread. */
    public static final SkillAccessContext NONE = new SkillAccessContext(null, null);

    /**
     * Returns whether any identity is bound to this context.
     *
     * @return {@code true} when the tenant or the session is present
     */
    public boolean hasIdentity() {
        return tenant != null || session != null;
    }
}
