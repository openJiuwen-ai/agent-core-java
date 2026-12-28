/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.patterns;

import com.openjiuwen.core.events.Event;
import com.openjiuwen.core.events.MatchPattern;
import com.openjiuwen.core.events.dto.PromptComposeInput;

/**
 * Routes {@code prompt.compose} events by model and trait pair.
 *
 * <p>Both fields are optional: {@code null} means "any". That allows a single handler to cover every
 * model while still being scoped to one trait.</p>
 *
 * @param model the model identifier to match, or {@code null} for any model
 * @param trait the trait to match, or {@code null} for any trait
 */
public record PromptComposePattern(String model, String trait) implements MatchPattern {

    @Override
    public boolean matches(Event<?, ?> event) {
        if (!(event.input() instanceof PromptComposeInput input)) {
            return false;
        }
        boolean isModelOk = model == null || model.equals(input.model());
        boolean isTraitOk = trait == null || trait.equals(input.trait());
        return isModelOk && isTraitOk;
    }
}
