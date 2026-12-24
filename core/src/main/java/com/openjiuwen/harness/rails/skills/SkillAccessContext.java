/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.skills;

import com.openjiuwen.core.multitenant.TenantContext;

/**
 * Identity context passed to {@link SkillAccessFilter} when the rail decides
 * whether a skill is visible to the current call.
 *
 * <p>The rail assembles this context at every read channel invocation: the
 * tenant from {@link com.openjiuwen.core.multitenant.TenantContextHolder} and
 * the session from the caller-resolved value when available (for example the
 * callback session of {@code beforeModelCall}), otherwise from
 * {@link com.openjiuwen.core.session.SessionContextHolder}. Fields may be
 * {@code null} — the host decides which holders it maintains.</p>
 *
 * <p>{@link #NONE} is used when no tenant is bound and no session can be
 * resolved, which happens on detached unit tests and on threads that carry no
 * host identity. A filter that denies skills on {@link #NONE} hides every
 * skill for those calls; see
 * {@link SkillAccessFilter#canAccess(SkillAccessContext, SkillDescriptor)}.</p>
 *
 * @param tenant tenant context bound to the calling thread, or {@code null}
 * @param session session resolved for the current call, or {@code null}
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
