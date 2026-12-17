package com.openjiuwen.core.events.dto;

/**
 * Input payload for {@code prompt.compose} output.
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
