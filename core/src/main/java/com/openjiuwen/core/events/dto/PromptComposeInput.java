/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.List;

/**
 * Input payload for {@code prompt.compose}.
 *
 * @param model    target model identifier, may be {@code null} when unspecified
 * @param trait    prompt trait or persona selector, may be {@code null}
 * @param sections already-rendered section bodies, in composition order
 */
public record PromptComposeInput(String model, String trait, List<String> sections) {

    public PromptComposeInput {
        sections = sections == null ? List.of() : List.copyOf(sections);
    }
}
