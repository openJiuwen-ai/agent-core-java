/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.List;

/**
 * Output payload for {@code extension.prepare}.
 *
 * @param handlerCount   number of handler declarations the factory produced
 * @param extensionIds   extension ids that are ready to publish
 * @param warnings       non-fatal notes raised during preparation
 */
public record PrepareOutput(int handlerCount, List<String> extensionIds, List<String> warnings) {

    public PrepareOutput {
        extensionIds = extensionIds == null ? List.of() : List.copyOf(extensionIds);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    /**
     * Whether preparation succeeded and produced at least one handler.
     *
     * @return {@code true} when {@code handlerCount} is positive
     */
    public boolean isReady() {
        return handlerCount > 0;
    }
}
