/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.security;

import com.openjiuwen.harness.superagent.trigger.TrustLevel;

/**
 * Taint attached to a task or tool call.
 *
 * <p>Combining two taints keeps the worse one: reading external content can
 * only lower trust, never raise it.</p>
 *
 * @param level current trust level
 * @since 0.1.17
 */
public record Taint(TrustLevel level) {

    public Taint {
        level = level == null ? TrustLevel.UNTRUSTED_EXTERNAL : level;
    }

    /**
     * Create a taint with the given trust level.
     *
     * @param level trust level to attach
     * @return taint carrying the given level
     */
    public static Taint of(TrustLevel level) {
        return new Taint(level);
    }

    /**
     * Create a taint at the untrusted external level.
     *
     * @return taint carrying the untrusted external level
     */
    public static Taint untrusted() {
        return new Taint(TrustLevel.UNTRUSTED_EXTERNAL);
    }

    /**
     * Combine with another level, keeping the worse one.
     *
     * @param other other trust level
     * @return combined taint
     */
    public Taint combine(TrustLevel other) {
        if (other == null) {
            return this;
        }
        return other.ordinal() > level.ordinal() ? new Taint(other) : this;
    }

    /**
     * Only owner-origin taint may write.
     *
     * @return {@code true} when the level is trusted owner or trusted internal
     */
    public boolean allowsWrite() {
        return level == TrustLevel.TRUSTED_OWNER || level == TrustLevel.TRUSTED_INTERNAL;
    }

    /**
     * Only owner-origin taint may resolve credential handles.
     *
     * @return {@code true} when the level is trusted owner
     */
    public boolean allowsCredentials() {
        return level == TrustLevel.TRUSTED_OWNER;
    }
}
