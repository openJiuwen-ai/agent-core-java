/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.api.spi;

/**
 * Delivers user-facing messages to a channel.
 *
 * <p>The runtime never talks to a transport directly; the host implements this
 * port for Web, IM, PR comments and CI summaries.</p>
 *
 * @since 0.1.17
 */
public interface UserDeliveryPort {

    /**
     * Deliver one message.
     *
     * @param message message to deliver
     */
    void deliver(DeliveryMessage message);

    /**
     * One outgoing message.
     *
     * @param channelId target channel
     * @param sessionId user-visible session
     * @param targetId channel-specific target (chat id, PR id, ...)
     * @param text shaped text ready for the channel
     * @param source stable source tag, e.g. {@code autonomy_result}
     * @param workerId worker the message originates from, or {@code null}
     * @param finalReply whether this closes the turn
     * @param actor explicit attribution rendered by the channel
     * @param proactiveRecId stable id for proactive results, e.g. {@code taskId#3};
     *                       {@code null} for replies to a user turn
     */
    record DeliveryMessage(String channelId, String sessionId, String targetId, String text,
                           String source, String workerId, boolean finalReply, DeliveryActor actor,
                           String proactiveRecId) {
    }
}
