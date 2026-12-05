/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.delivery;

import com.openjiuwen.harness.superagent.api.spi.DeliveryActor;
import com.openjiuwen.harness.superagent.api.spi.UserDeliveryPort;
import com.openjiuwen.core.common.logging.Loggers;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

/**
 * Single exit for user-facing messages.
 *
 * <p>Applies the channel policy, then hands the message to the host port.
 * Delivery failures are reported to the caller instead of being swallowed.</p>
 *
 * @since 0.1.17
 */
public final class DeliveryDispatcher {

    /** Stable source tag for asynchronous results. */
    public static final String SOURCE_RESULT = "autonomy_result";

    /** Stable source tag for master replies. */
    public static final String SOURCE_REPLY = "autonomy_reply";

    private final UserDeliveryPort port;
    private final ChannelResponsePolicy policy;
    private final UnaryOperator<String> textSanitizer;
    private final AtomicLong resultSequence = new AtomicLong();

    public DeliveryDispatcher(UserDeliveryPort port, ChannelResponsePolicy policy) {
        this(port, policy, null);
    }

    /**
     * Create a dispatcher with a host-specific delivery sanitizer.
     *
     * @param port host delivery port
     * @param policy channel shaping policy
     * @param textSanitizer applied to every delivered text before shaping,
     *        or {@code null} for no sanitization
     */
    public DeliveryDispatcher(UserDeliveryPort port, ChannelResponsePolicy policy,
            UnaryOperator<String> textSanitizer) {
        this.port = Objects.requireNonNull(port, "port must not be null");
        this.policy = policy == null ? new ChannelResponsePolicy() : policy;
        this.textSanitizer = textSanitizer == null ? UnaryOperator.identity() : textSanitizer;
    }

    /**
     * Shape and deliver one message.
     *
     * @param channelId target channel
     * @param sessionId user-visible session
     * @param targetId channel-specific target
     * @param text raw text
     * @param workerId originating worker, or {@code null}
     * @param finalReply whether this closes the turn
     * @return {@code true} when the host accepted the message
     */
    public boolean deliver(String channelId, String sessionId, String targetId, String text,
                           String workerId, boolean finalReply) {
        return deliver(channelId, sessionId, targetId, text, workerId, finalReply,
                workerId == null ? DeliveryActor.master() : DeliveryActor.worker(workerId, workerId));
    }

    /**
     * Shape and deliver one message with explicit attribution.
     *
     * @param channelId target channel
     * @param sessionId user-visible session
     * @param targetId channel-specific target
     * @param text raw text
     * @param workerId originating worker, or {@code null}
     * @param finalReply whether this closes the turn
     * @param actor explicit attribution
     * @return {@code true} when the host accepted the message
     */
    public boolean deliver(String channelId, String sessionId, String targetId, String text,
                           String workerId, boolean finalReply, DeliveryActor actor) {
        return deliver(channelId, sessionId, targetId, text, workerId, finalReply, actor, null);
    }

    /**
     * Shape and deliver one message with explicit attribution and a stable result id.
     *
     * <p>Proactive results must carry a stable id; without it multiple background
     * results would be appended to the same user-visible bubble.</p>
     *
     * @param channelId target channel
     * @param sessionId user-visible session
     * @param targetId channel-specific target
     * @param text raw text
     * @param workerId originating worker, or {@code null}
     * @param finalReply whether this closes the turn
     * @param actor explicit attribution
     * @param proactiveRecId stable result id, or {@code null} to derive one
     * @return {@code true} when the host accepted the message
     */
    public boolean deliver(String channelId, String sessionId, String targetId, String text,
                           String workerId, boolean finalReply, DeliveryActor actor,
                           String proactiveRecId) {
        String shaped = policy.shape(textSanitizer.apply(text), policy.styleFor(channelId));
        String recId = proactiveRecId;
        if (recId == null && workerId != null) {
            recId = workerId + "#" + resultSequence.incrementAndGet();
        }
        String source = recId == null ? SOURCE_REPLY : SOURCE_RESULT;
        try {
            port.deliver(new UserDeliveryPort.DeliveryMessage(
                    channelId, sessionId, targetId, shaped, source, workerId, finalReply, actor, recId));
            Loggers.AGENT.info("autonomy delivery sent: channel={}, session={}, worker={}, source={}, "
                            + "final={}, recId={}, chars={}",
                    channelId, sessionId, workerId, source, finalReply, recId,
                    shaped == null ? 0 : shaped);
            return true;
        } catch (RuntimeException error) {
            Loggers.AGENT.warning("autonomy delivery failed: channel=" + channelId
                    + " session=" + sessionId, error);
            return false;
        }
    }
}
