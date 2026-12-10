/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.rail;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * Input data for the {@link AgentCallbackEvent#ON_USER_MESSAGE} event.
 *
 * <p>Fired once per batch of consumed inputs, before they are joined into the
 * single user message that enters the conversation. Rails edit {@link #parts}
 * in place. Whatever survives is joined with newlines.</p>
 *
 * <p>Mirrors Python's {@code UserMessageInputs} in
 * {@code openjiuwen/core/single_agent/rail/base.py}.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class UserMessageInputs implements EventInputs {
    /** Queued inputs, oldest first. Mutable; rails drop, rewrite, or prepend entries. */
    private List<String> parts;

    /**
     * Where the batch came from: {@code query}, {@code steering}, or {@code resume}.
     */
    private String source = "query";

    public UserMessageInputs() {
        this.parts = new ArrayList<>();
    }

    public UserMessageInputs(List<String> parts, String source) {
        this.parts = parts == null ? new ArrayList<>() : parts;
        if (source != null && !source.isBlank()) {
            this.source = source;
        }
    }

    public List<String> getParts() {
        if (parts == null) {
            parts = new ArrayList<>();
        }
        return parts;
    }

    public void setParts(List<String> parts) {
        this.parts = parts == null ? new ArrayList<>() : parts;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source == null || source.isBlank() ? "query" : source;
    }
}
