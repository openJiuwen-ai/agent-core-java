/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.Objects;

/**
 * Input payload for {@code package.pre_install}.
 *
 * @param pluginId   the plugin being installed
 * @param version    the version being installed
 * @param sourcePath filesystem path the package was read from
 */
public record PackageInstallInput(String pluginId, String version, String sourcePath) {

    public PackageInstallInput {
        Objects.requireNonNull(pluginId, "pluginId");
        Objects.requireNonNull(version, "version");
    }
}
