/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

/**
 * Normalizes the display fields written into {@link SubagentMetadata}.
 *
 * <p>Mirrors {@code resolve_presentation} in
 * {@code openjiuwen/harness/subagent_runtime/models.py}: the display name falls back
 * {@code displayName -> card.name -> subagentType} and the role falls back to the agent card
 * description truncated to 200 characters.</p>
 *
 * @param displayName resolved display name, never blank
 * @param role resolved role description, possibly empty
 * @since 0.1.19
 */
public record SubagentPresentation(String displayName, String role) {

    /** Maximum length kept from an agent card description used as a role. */
    public static final int ROLE_MAX_LEN = 200;

    /**
     * Resolves the presentation fields.
     *
     * @param displayName caller supplied display name, may be {@code null}
     * @param role caller supplied role, may be {@code null}
     * @param subagentType requested subagent type, used as the last display-name fallback
     * @param agentCard the resolved subagent spec or its card, may be {@code null}
     * @return resolved presentation
     */
    public static SubagentPresentation resolve(String displayName, String role, String subagentType,
            Object agentCard) {
        String cardName = "";
        String cardRole = "";
        CardFields fields = readCard(agentCard);
        if (fields != null) {
            cardName = fields.name();
            cardRole = fields.role();
        }
        String resolvedName = firstNonBlank(displayName, cardName, subagentType);
        String resolvedRole = firstNonBlank(role, cardRole);
        return new SubagentPresentation(resolvedName, resolvedRole);
    }

    private static CardFields readCard(Object agentCard) {
        if (agentCard == null) {
            return null;
        }
        String name = "";
        String description = "";
        if (agentCard instanceof com.openjiuwen.core.common.schema.BaseCard card) {
            name = card.getName() == null ? "" : card.getName().strip();
            description = card.getDescription() == null ? "" : card.getDescription().strip();
        } else if (agentCard instanceof com.openjiuwen.harness.subagents.SubAgentConfig spec) {
            name = spec.getAgentCard() == null || spec.getAgentCard().getName() == null
                    ? "" : spec.getAgentCard().getName().strip();
            description = spec.getAgentCard() == null || spec.getAgentCard().getDescription() == null
                    ? "" : spec.getAgentCard().getDescription().strip();
        } else if (agentCard instanceof com.openjiuwen.harness.schema.DeepAgentConfig.SubAgentConfig legacy) {
            name = legacy.getName() == null ? "" : legacy.getName().strip();
            description = legacy.getDescription() == null ? "" : legacy.getDescription().strip();
        }
        if (description.length() > ROLE_MAX_LEN) {
            description = description.substring(0, ROLE_MAX_LEN);
        }
        return new CardFields(name, description);
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.strip().isEmpty()) {
                return candidate.strip();
            }
        }
        return "";
    }

    private record CardFields(String name, String role) {
    }
}
