/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.List;
import java.util.Objects;

/**
 * Input payload for {@code extension.prepare}.
 *
 * @param pluginId the plugin entering the prepare stage
 * @param module   the fully-qualified {@code ExtensionFactory} implementation class
 * @param requires other extension ids this module depends on
 */
public record PrepareInput(String pluginId, String module, List<String> requires) {

    public PrepareInput {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(module, "module");
        requires = requires == null ? List.of() : List.copyOf(requires);
    }
}
