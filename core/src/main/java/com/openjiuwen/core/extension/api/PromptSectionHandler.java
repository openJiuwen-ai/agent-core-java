/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.api;

import com.openjiuwen.core.events.dto.PromptSectionInput;

/**
 * Functional interface for rendering a prompt section.
 *
 * <p>Plugin developers implement this as a lambda and pass it to
 * {@link Plugin#registerPromptSection}.
 *
 * @since 2026-12-17
 */
@FunctionalInterface
public interface PromptSectionHandler {
    /**
     * Renders a prompt section.
     *
     * @param input    section request (name, context variables)
     * @param previous previous handler's output in the chain (may be {@code null})
     * @return the section text
     */
    String handle(PromptSectionInput input, String previous);
}
