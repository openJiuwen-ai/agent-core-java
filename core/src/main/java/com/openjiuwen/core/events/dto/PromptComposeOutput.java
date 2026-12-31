/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

/**
 * Output payload for {@code prompt.compose}.
 *
 * @param composedPrompt the assembled prompt text
 * @param tokenCount     estimated token count, {@code -1} when not computed
 */
public record PromptComposeOutput(String composedPrompt, int tokenCount) {

    /**
     * Creates an output without a token estimate.
     *
     * @param composedPrompt the assembled prompt text
     */
    public PromptComposeOutput(String composedPrompt) {
        this(composedPrompt, -1);
    }
}
