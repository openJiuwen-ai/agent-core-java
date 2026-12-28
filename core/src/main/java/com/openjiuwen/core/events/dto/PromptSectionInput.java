/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.Map;
import java.util.Objects;

/**
 * Input payload for {@code prompt.section}.
 *
 * @param name    the section name, used by {@code PromptSectionPattern} for routing
 * @param context ambient values a section may reference while rendering
 */
public record PromptSectionInput(String name, Map<String, Object> context) {

    public PromptSectionInput {
        Objects.requireNonNull(name, "name");
        context = context == null ? Map.of() : Map.copyOf(context);
    }

    /**
     * Creates a section input without ambient context.
     *
     * @param name the section name
     */
    public PromptSectionInput(String name) {
        this(name, Map.of());
    }
}
