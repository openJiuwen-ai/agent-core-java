/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Content hashing used by script records and secret fingerprints.
 *
 * <p>Only the first 16 hex characters are kept: the value never leaves the process
 * and only serves deduplication and record identity.</p>
 *
 * @since 0.1.19
 */
final class AgentGuardHashing {

    private static final String ALGORITHM = "SHA-256";
    private static final int HASH_PREFIX_LENGTH = 16;

    private AgentGuardHashing() {
        throw new UnsupportedOperationException("utility class");
    }

    /**
     * Returns the first 16 hex characters of the SHA-256 digest of the text.
     *
     * @param text source text, {@code null} is treated as empty
     * @return hash prefix, never {@code null}
     */
    static String shortHash(String text) {
        String source = text == null ? "" : text;
        try {
            MessageDigest digest = MessageDigest.getInstance(ALGORITHM);
            byte[] hashed = digest.digest(source.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(HASH_PREFIX_LENGTH);
            for (byte value : hashed) {
                builder.append(Character.forDigit((value >> 4) & 0x0F, 16));
                builder.append(Character.forDigit(value & 0x0F, 16));
                if (builder.length() >= HASH_PREFIX_LENGTH) {
                    break;
                }
            }
            return builder.substring(0, Math.min(HASH_PREFIX_LENGTH, builder.length()));
        } catch (NoSuchAlgorithmException exception) {
            // SHA-256 is mandatory for every Java platform; degrade to a stable fallback.
            return Integer.toHexString(source.hashCode());
        }
    }
}
