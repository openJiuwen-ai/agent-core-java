/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.api;

import com.openjiuwen.core.events.dto.PromptComposeInput;

/**
 * Functional interface for composing a full prompt.
 *
 * <p>Plugin developers implement this as a lambda and pass it to
 * {@link Plugin#registerPromptCompose}.
 *
 * @since 2026-12-17
 */
@FunctionalInterface
public interface PromptComposeHandler {
    /**
     * Composes a full prompt from rendered sections.
     *
     * @param input    compose request (model, trait, rendered section list)
     * @param previous previous handler's output in the chain (empty string for the first handler)
     * @return the composed prompt text
     */
    String handle(PromptComposeInput input, String previous);
}
