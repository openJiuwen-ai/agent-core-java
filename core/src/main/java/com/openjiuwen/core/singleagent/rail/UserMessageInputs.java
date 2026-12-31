/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.rail;

import java.util.ArrayList;
import java.util.List;

/**
 * Input data for the {@link AgentCallbackEvent#ON_USER_MESSAGE} event.
 *
 * <p>Mirrors Python's {@code UserMessageInputs} in
 * {@code openjiuwen/core/single_agent/rail/base.py}.</p>
 *
 * <p>Fired once per batch of consumed inputs, before they are joined into the single
 * user message that enters the conversation. This is the only point at which a rail
 * can act on inputs as inputs: afterwards they are one ordinary history message that
 * may be compacted, summarized or dropped, and reaching back to it by position is not
 * safe.</p>
 *
 * <p>{@code parts} carries the queued inputs, oldest first, as a mutable list. Rails
 * edit it in place; whatever survives is joined with newlines into the message body,
 * so an entry is a whole input — dropping one costs nothing to the rest.</p>
 *
 * @since 0.1.19
 */
public class UserMessageInputs implements EventInputs {
    /** Source of a new round's query or a follow-up. */
    public static final String SOURCE_QUERY = "query";

    /** Source of a workflow interrupt being resumed. */
    public static final String SOURCE_RESUME = "resume";

    private final List<String> parts = new ArrayList<>();

    private String source = SOURCE_QUERY;

    private String messageOrigin;

    /**
     * Creates inputs with one part.
     *
     * @param part   single input text, may be empty
     * @param source where the batch came from, {@code null} keeps {@code query}
     */
    public UserMessageInputs(String part, String source) {
        if (part != null) {
            parts.add(part);
        }
        this.source = source == null || source.isBlank() ? SOURCE_QUERY : source;
    }

    /**
     * Creates inputs from a batch of parts.
     *
     * @param parts  queued inputs, oldest first, copied into the mutable part list
     * @param source where the batch came from, {@code null} keeps {@code query}
     */
    public UserMessageInputs(List<String> parts, String source) {
        if (parts != null) {
            for (String part : parts) {
                if (part != null) {
                    this.parts.add(part);
                }
            }
        }
        this.source = source == null || source.isBlank() ? SOURCE_QUERY : source;
    }

    /**
     * Returns the mutable part list rails edit in place.
     *
     * @return live part list, oldest first
     */
    public List<String> getParts() {
        return parts;
    }

    /**
     * Replaces the part list with the given texts.
     *
     * @param parts new parts, oldest first; {@code null} entries are dropped
     */
    public void setParts(List<String> parts) {
        this.parts.clear();
        if (parts != null) {
            for (String part : parts) {
                if (part != null) {
                    this.parts.add(part);
                }
            }
        }
    }

    /**
     * Returns where the batch came from.
     *
     * @return {@code query} or {@code resume}
     */
    public String getSource() {
        return source;
    }

    /**
     * Returns the resolved message origin of the consumed inputs.
     *
     * @return origin constant, or {@code null} for genuine user input
     */
    public String getMessageOrigin() {
        return messageOrigin;
    }

    /**
     * Sets the resolved message origin before rails inspect the inputs.
     *
     * @param messageOrigin origin constant, or {@code null} for genuine user input
     */
    public void setMessageOrigin(String messageOrigin) {
        this.messageOrigin = messageOrigin;
    }
}
