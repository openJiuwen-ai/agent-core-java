/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import java.util.Objects;

/**
 * Identity of a skill: {@code skill_name + source + version + permissions_hash + skill_md_hash}.
 *
 * <p>A grant and a manifest refer to the same skill only when all five parts are equal. The manifest and body
 * digests make the identity change whenever the permission declaration or the {@code SKILL.md} body changes, so a
 * grant approved for one version never activates for another.</p>
 */
public record SkillIdentity(String skillName, String source, String version, String permissionsHash,
        String skillMdHash) {
    public SkillIdentity {
        Objects.requireNonNull(skillName, "skillName");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(permissionsHash, "permissionsHash");
        skillMdHash = skillMdHash == null ? "" : skillMdHash;
    }
}
