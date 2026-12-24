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
 * applied when the visible-skill snapshot is (re)built, so every consumer
 * channel — the {@code skills} prompt section, {@code list_skill} output and
 * {@code skill_tool} lookups — observes the same filtered result within one
 * model call.</p>
 *
 * <p>The {@link SkillAccessContext} argument carries the tenant and session
 * bound to the calling thread, so implementations resolve the current
 * principal from the context instead of reading thread-locals themselves.
 * The context is {@link SkillAccessContext#NONE} when the host bound neither
 * holder. Denying skills on {@code NONE} also blocks remote skill
 * installation, because that worker thread carries no host identity;
 * prefer deciding by {@link SkillAccessContext#hasIdentity()} and deny only
 * when an identity is present but lacks the permission.</p>
 *
 * <p>A skill is hidden from the model when this method returns {@code false}
 * or throws; a throwing filter never fails the whole agent invocation, it
 * only denies the individual skill.</p>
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
