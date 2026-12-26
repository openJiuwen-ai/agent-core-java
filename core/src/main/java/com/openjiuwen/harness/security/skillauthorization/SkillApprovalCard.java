/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The structured contract of a skill approval card, rendered by the Web and CLI front ends.
 *
 * <p>{@link #toMap()} is a stable JSON structure. The front end recognizes the card by {@code kind + version} and
 * answers with one of {@link #actions()}, each a {@link SkillApprovalAction} value. {@code approve_session} appears
 * only for a built-in skill. An answer the gate cannot recognize is rejected.</p>
 *
 * <p>Mirrors {@code SkillApprovalCard} in {@code openjiuwen/harness/security/skill_authorization/models.py}.</p>
 *
 * @param skillName name of the skill
 * @param source source label of the skill
 * @param version version of the skill, or {@code null}
 * @param trust trust marker of the skill
 * @param permissionsHash digest of the permission declaration
 * @param agentScopeId authorization scope the card belongs to
 * @param diff what the overlay changes
 * @param actions wire values of the actions the user may take, in display order
 * @param cachedDecision wire value of an earlier in-session decision, or {@code null}
 */
public record SkillApprovalCard(String skillName, String source, String version, SkillTrustLevel trust,
        String permissionsHash, String agentScopeId, SkillPermissionDiff diff, List<String> actions,
        String cachedDecision) {
    /**
     * Card kind written to {@code kind}.
     */
    public static final String KIND = "skill_approval";

    /**
     * Protocol version written to {@code schema_version}; a front end pins it.
     */
    public static final int VERSION = 1;

    public SkillApprovalCard {
        diff = diff == null ? SkillPermissionDiff.empty() : diff;
        actions = actions == null ? List.of() : List.copyOf(actions);
    }

    /**
     * Returns the wire form of the card, carried under
     * {@link SkillPermissionSchema#SKILL_APPROVAL_CARD_EXTENSION_KEY}.
     *
     * @return the wire form of the card, carried under
     *         {@link SkillPermissionSchema#SKILL_APPROVAL_CARD_EXTENSION_KEY}
     */
    public Map<String, Object> toMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kind", KIND);
        result.put("schema_version", VERSION);
        result.put("skill_name", skillName);
        result.put("source", source);
        result.put("version", version);
        result.put("trust", Objects.requireNonNull(trust, "trust").value());
        result.put("permissions_hash", permissionsHash);
        result.put("agent_scope_id", agentScopeId);
        result.put("cached_decision", cachedDecision);
        result.put("diff", diff.toMap());
        result.put("actions", actions);
        return result;
    }
}
