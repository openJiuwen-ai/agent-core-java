/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.core.runner.mq;

/**
 * Abstract subscription that processes received messages.
 *
 * <p>Mirrors Python's {@code SubscriptionBase} in
 * {@code openjiuwen/core/runner/message_queue_base.py}.
 */
public abstract class SubscriptionBase {

    public void setMessageHandler(AsyncMessageHandler<Object, Object> handler) {
    }

    public void activate() {
    }

    public void deactivate() {
    }

    public boolean isActive() {
        return false;
    }

    /**
     * Pause fetching so the broker or local buffer retains unconsumed messages.
     */
    public void pause() {
        // No-op until a subclass can retain unconsumed messages.
    }

    /**
     * Resume fetching after {@link #pause()}.
     */
    public void resume() {
        // No-op until a subclass can resume fetching.
    }

    /**
     * Reports whether fetching is paused.
     *
     * @return {@code false} until a subclass tracks pause state
     */
    public boolean isPaused() {
        return false;
    }

    /**
     * Hint the maximum in-flight / prefetch window. {@code 0} means pause.
     *
     * @param prefetch target prefetch size
     */
    public void setPrefetch(int prefetch) {
        // No-op until a subclass stores the prefetch hint.
    }

    /**
     * Returns the prefetch hint currently applied.
     *
     * @return {@code 0} until a subclass stores a prefetch size
     */
    public int getPrefetch() {
        return 0;
    }

    /**
     * Local unconsumed depth, if the subscription keeps a buffer.
     *
     * @return queued message count, or {@code 0} when unknown
     */
    public int queuedDepth() {
        return 0;
    }
}
