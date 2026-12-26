/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.skills;

import com.openjiuwen.harness.tools.skills.SkillDescriptor;

/**
 * Decides which skills are visible to the model when the static
 * {@code enabledSkills} / {@code disabledSkills} lists of {@link SkillUseRail}
 * cannot express the policy — for example per-user or per-role permissions.
 *
 * <p>Install an implementation with
 * {@link SkillUseRail#setSkillAccessFilter(SkillAccessFilter)}. The filter is
 * applied on every read channel — the {@code skills} prompt section,
 * {@code list_skill} output and {@code skill_tool} lookups — with the identity
 * bound to the calling thread, so concurrent sessions that share one rail never
 * observe each other's permissions. Filter results are cached per principal
 * and per snapshot; a filter change or skill rescan clears the cache and takes
 * effect immediately.</p>
 *
 * <p>The {@link SkillAccessContext} argument carries the tenant and session of
 * the current call. The session is the one already resolved by the caller when
 * available (for example the callback session of {@code beforeModelCall}),
 * otherwise the session bound to the calling thread. The context is
 * {@link SkillAccessContext#NONE} when neither is available; deciding by
 * {@link SkillAccessContext#hasIdentity()} and denying only when an identity
 * is present but lacks the permission keeps the rail usable on threads that
 * carry no host identity. Remote skill installation does not pass this
 * filter — installing a skill is separate from making it visible.</p>
 *
 * <p>A skill is hidden from the model when this method returns {@code false}
 * or throws one of the common runtime failures ({@code IllegalArgumentException},
 * {@code IllegalStateException}, {@code NullPointerException}); the failing skill
 * is denied while the agent invocation continues. Any other exception propagates
 * with regular Java semantics.</p>
 *
 * <p>For stable prompts and repeatable {@code list_skill} results (important
 * for provider-side prompt caching), implementations should be deterministic
 * for a given context: the same principal and skill should keep producing the
 * same answer while a session runs.</p>
 *
 * @since 0.1.19
 */
@FunctionalInterface
public interface SkillAccessFilter {
    /**
     * Returns whether {@code skill} may be listed and read for the principal
     * described by {@code context}.
     *
     * @param context tenant and session bound to the calling thread
     * @param skill candidate skill discovered by the rail
     * @return {@code true} when the skill is accessible
     */
    boolean canAccess(SkillAccessContext context, SkillDescriptor skill);
}
