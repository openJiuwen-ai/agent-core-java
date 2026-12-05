/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

/**
 * Trust level derived from the transport and the sender identity.
 *
 * <p>Trust only descends: a trigger from an untrusted source never gains
 * capabilities further down the pipeline.</p>
 *
 * @since 0.1.17
 */
public enum TrustLevel {
    TRUSTED_OWNER,
    TRUSTED_INTERNAL,
    UNTRUSTED_EXTERNAL
}
