/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

/**
 * Output payload for {@code tool.check}.
 *
 * @param decision verdict for the tool invocation
 * @param reason   human-readable explanation shown when the decision is not {@link Decision#ALLOW}
 */
public record ToolCheckOutput(Decision decision, String reason) {

    /** Permission verdict for a tool invocation. */
    public enum Decision {
        /** The invocation proceeds without prompting. */
        ALLOW,

        /** The invocation requires explicit user confirmation. */
        ASK,

        /** The invocation is rejected. */
        DENY
    }

    /**
     * Convenience factory for an allow verdict.
     *
     * @return an allow output with no reason
     */
    public static ToolCheckOutput allow() {
        return new ToolCheckOutput(Decision.ALLOW, null);
    }

    /**
     * Convenience factory for a deny verdict.
     *
     * @param reason explanation surfaced to the caller
     * @return a deny output
     */
    public static ToolCheckOutput deny(String reason) {
        return new ToolCheckOutput(Decision.DENY, reason);
    }
}
