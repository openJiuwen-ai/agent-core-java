/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.realtime;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * Reference to a media artifact.
 *
 * <p>Media never enters the model context; only the reference and a short
 * description do.</p>
 *
 * @param id stable media identifier
 * @param kind media kind, e.g. {@code image}, {@code audio}, {@code video}
 * @param localPath local file path
 * @param duration media duration; zero for still images
 * @param metadata free-form attributes
 * @since 0.1.17
 */
public record MediaRef(String id, String kind, Path localPath, Duration duration,
                        Map<String, Object> metadata) {

    public MediaRef {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id must not be blank");
        }
        kind = kind == null ? "unknown" : kind;
        duration = duration == null ? Duration.ZERO : duration;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    /**
     * URI form injected into prompts.
     *
     * @return the stable media URI for this reference
     */
    public String uri() {
        return "media://" + id;
    }
}
