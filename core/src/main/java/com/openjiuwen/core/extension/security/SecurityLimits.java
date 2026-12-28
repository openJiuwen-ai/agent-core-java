/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.security;

/**
 * Archive inspection limits, mirroring the Python implementation's thresholds.
 *
 * <p>These bound what a hostile artifact can cost the platform during extraction. They are
 * intentionally generous enough for real plugins and tight enough that a decompression bomb hits a
 * limit long before it exhausts memory.</p>
 *
 * @param maxEntryCount   maximum number of entries in the archive
 * @param maxEntrySize    maximum uncompressed size of a single entry
 * @param maxTotalSize    maximum total uncompressed size across all entries
 * @param maxPathDepth    maximum directory depth of an entry path
 * @param maxCompressRatio maximum tolerated ratio of uncompressed to compressed size
 */
public record SecurityLimits(
        int maxEntryCount,
        long maxEntrySize,
        long maxTotalSize,
        int maxPathDepth,
        double maxCompressRatio) {

    /** Defaults aligned with the design document's security section. */
    public static final SecurityLimits DEFAULT = new SecurityLimits(
            10_000,
            32L * 1024 * 1024,
            512L * 1024 * 1024,
            32,
            200.0d);

    public SecurityLimits {
        if (maxEntryCount <= 0) {
            throw new IllegalArgumentException("maxEntryCount must be positive");
        }
        if (maxEntrySize <= 0) {
            throw new IllegalArgumentException("maxEntrySize must be positive");
        }
        if (maxTotalSize <= 0) {
            throw new IllegalArgumentException("maxTotalSize must be positive");
        }
        if (maxPathDepth <= 0) {
            throw new IllegalArgumentException("maxPathDepth must be positive");
        }
        if (maxCompressRatio <= 0) {
            throw new IllegalArgumentException("maxCompressRatio must be positive");
        }
    }
}
