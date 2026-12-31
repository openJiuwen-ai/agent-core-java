/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events.dto;

import java.util.Objects;

/**
 * Input payload shared by the {@code fs.*} interception points.
 *
 * @param path   the filesystem path being touched
 * @param offset byte or line offset for read operations
 * @param limit  maximum number of units to read
 */
public record FsPathInput(String path, long offset, long limit) {

    public FsPathInput {
        Objects.requireNonNull(path, "path");
    }

    /**
     * Creates an input addressing the entire path.
     *
     * @param path the filesystem path being touched
     */
    public FsPathInput(String path) {
        this(path, 0L, -1L);
    }
}
