/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api.spi;

import com.openjiuwen.harness.superagent.trigger.Trigger;

import java.util.function.Consumer;

/**
 * Host-provided event source.
 *
 * <p>Implementations normalize platform events (IM, code platform, pipeline,
 * scheduler) into {@link Trigger} instances and push them to the sink.</p>
 *
 * @since 0.1.17
 */
public interface TriggerSource extends AutoCloseable {
    /**
     * Stable source identifier, e.g. {@code im.feishu}.
     *
     * @return stable identifier of this source
     */
    String sourceId();

    /**
     * Start pushing triggers.
     *
     * @param sink consumer invoked for every trigger
     */
    void start(Consumer<Trigger> sink);

    /**
     * Stop pushing triggers and release transport resources.
     */
    void stop();

    @Override
    default void close() {
        stop();
    }
}
