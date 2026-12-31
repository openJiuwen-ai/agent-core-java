/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.prompts.sections;

import com.openjiuwen.core.singleagent.prompts.PromptSection;

import java.util.Map;

/**
 * System prompt section describing the subagent runtime tools.
 *
 * <p>Mirrors Python's {@code build_subagent_tools_section} in
 * {@code openjiuwen/harness/prompts/sections/subagent_tools.py}, including the optional extension
 * body appended by {@link #buildSubagentToolsSection(String, String)}.</p>
 *
 * @since 0.1.19
 */
public final class SubagentToolsSection {

    /** Priority of the section inside the assembled system prompt. */
    public static final int PRIORITY = 85;

    /** Language key used when the caller does not supply one. */
    private static final String DEFAULT_LANGUAGE = "cn";
    private static final String LANGUAGE_EN = "en";

    private static final String SUBAGENT_SYSTEM_PROMPT_CN =
            "用户或适用的 AGENTS.md、技能明确要求委派时，才把范围清晰、可以独立并行的任务交给常驻子 Agent。"
                    + "独立任务并行发起，分开写入范围。自己完成阻塞下一步的工作，同轮收齐并核验结果。";

    private static final String SUBAGENT_SYSTEM_PROMPT_EN =
            "Delegate independent work to persistent subagents only when the user or applicable "
                    + "AGENTS.md or skill instructions request delegation. Launch independent work together, "
                    + "separate write scopes, keep blocking work local and collect and verify the results in the same turn.";

    private static final Map<String, String> SUBAGENT_SYSTEM_PROMPT = Map.of(
            DEFAULT_LANGUAGE, SUBAGENT_SYSTEM_PROMPT_CN,
            LANGUAGE_EN, SUBAGENT_SYSTEM_PROMPT_EN
    );

    private SubagentToolsSection() {
    }

    /**
     * Returns the section body for the requested language.
     *
     * @param language {@code en} selects English, anything else selects Chinese
     * @return section body, never {@code null}
     */
    public static String buildSubagentToolsPrompt(String language) {
        return SUBAGENT_SYSTEM_PROMPT.getOrDefault(language, SUBAGENT_SYSTEM_PROMPT.get(DEFAULT_LANGUAGE));
    }

    /**
     * Builds the prompt section carrying the subagent tools description.
     *
     * @param language {@code en} selects English, anything else selects Chinese
     * @return prompt section bound to {@link SectionName#SUBAGENT_TOOLS}
     */
    public static PromptSection buildSubagentToolsSection(String language) {
        return buildSubagentToolsSection(language, null);
    }

    /**
     * Builds the prompt section, appending host supplied extension content when present.
     *
     * @param language {@code en} selects English, anything else selects Chinese
     * @param extensionContent extra body appended after the built-in text, may be {@code null}
     * @return prompt section bound to {@link SectionName#SUBAGENT_TOOLS}
     */
    public static PromptSection buildSubagentToolsSection(String language, String extensionContent) {
        String effectiveLanguage = language == null || language.isBlank() ? DEFAULT_LANGUAGE : language;
        String content = buildSubagentToolsPrompt(effectiveLanguage);
        if (extensionContent != null && !extensionContent.isBlank()) {
            content = content.stripTrailing() + "\n\n" + extensionContent.strip() + "\n";
        }
        return new PromptSection(
                SectionName.SUBAGENT_TOOLS,
                Map.of(effectiveLanguage, content),
                PRIORITY
        );
    }
}
