/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.patterns;

import com.openjiuwen.core.events.Event;
import com.openjiuwen.core.events.MatchPattern;
import com.openjiuwen.core.events.dto.PromptSectionInput;

import java.util.Objects;

/**
 * Routes {@code prompt.section} events to a single named section.
 *
 * @param sectionName the section name to match, for example {@code system_preamble}
 */
public record PromptSectionPattern(String sectionName) implements MatchPattern {

    public PromptSectionPattern {
        Objects.requireNonNull(sectionName, "sectionName");
    }

    @Override
    public boolean matches(Event<?, ?> event) {
        return event.input() instanceof PromptSectionInput input && sectionName.equals(input.name());
    }
}
