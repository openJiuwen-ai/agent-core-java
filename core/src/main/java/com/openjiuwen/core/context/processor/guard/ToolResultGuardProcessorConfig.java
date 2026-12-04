/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.openjiuwen.core.foundation.tool.Tool;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Configuration of {@link ToolResultGuardProcessor} (FEAT-070).
 *
 * <p>{@code enabled} and {@code timeoutMs} are plain values carried by the
 * {@code context_processors} JSON path. {@code trustedLookup} and
 * {@code toolLookup} are code objects injected by the assembling host
 * (harness rail wiring or direct construction); they are excluded from JSON
 * serialization. When a lookup is absent, the matching resolution returns
 * undeclared, which keeps the fail-closed direction: no declaration means
 * the result is guarded.</p>
 *
 * @since 2026-12-04
 */
public class ToolResultGuardProcessorConfig {
    /** Master switch: {@code false} short-circuits the whole pipeline. */
    private boolean isEnabled = true;

    /** Timeout of one guard-hook invocation in milliseconds. */
    private long timeoutMs = 2000L;

    /** Resolves a tool or sub-agent name to its trusted declaration; null-safe. */
    @JsonIgnore
    private Function<String, Boolean> trustedLookup;

    /** Resolves a tool name to the registered tool instance for unwrapping. */
    @JsonIgnore
    private Function<String, Tool> toolLookup;

    /** Host exemption allowlist (tool or sub-agent names); veto-only, no pardon power. */
    private List<String> trustedTools = new ArrayList<>();

    /**
     * Returns the master switch state.
     *
     * @return {@code true} when the pipeline participates in message processing
     */
    public boolean isEnabled() {
        return isEnabled;
    }

    /**
     * Sets the master switch state.
     *
     * @param isEnabled master switch state
     */
    public void setEnabled(boolean isEnabled) {
        this.isEnabled = isEnabled;
    }

    /**
     * Returns the guard-hook invocation timeout.
     *
     * @return timeout in milliseconds
     */
    public long getTimeoutMs() {
        return timeoutMs;
    }

    /**
     * Sets the guard-hook invocation timeout.
     *
     * @param timeoutMs timeout in milliseconds; non-positive falls back to 2000
     */
    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs <= 0 ? 2000L : timeoutMs;
    }

    /**
     * Returns the name-to-trusted lookup function.
     *
     * @return lookup function or {@code null} when not injected
     */
    public Function<String, Boolean> getTrustedLookup() {
        return trustedLookup;
    }

    /**
     * Sets the name-to-trusted lookup function covering both tool cards and
     * sub-agent cards.
     *
     * @param trustedLookup lookup function; {@code null} keeps everything undeclared
     */
    public void setTrustedLookup(Function<String, Boolean> trustedLookup) {
        this.trustedLookup = trustedLookup;
    }

    /**
     * Returns the name-to-tool-instance lookup function.
     *
     * @return lookup function or {@code null} when not injected
     */
    public Function<String, Tool> getToolLookup() {
        return toolLookup;
    }

    /**
     * Sets the name-to-tool-instance lookup used for sub-agent unwrapping.
     *
     * @param toolLookup lookup function; {@code null} disables unwrapping
     */
    public void setToolLookup(Function<String, Tool> toolLookup) {
        this.toolLookup = toolLookup;
    }

    /**
     * Returns the host exemption allowlist.
     *
     * @return allowlist of tool or sub-agent names; empty means everything is guarded
     */
    public List<String> getTrustedTools() {
        return trustedTools;
    }

    /**
     * Sets the host exemption allowlist (double consent, L2 §3.6): exemption
     * requires a {@code TRUE} card declaration <b>and</b> a name in this list;
     * the list has no pardon power over {@code FALSE} or undeclared tools.
     *
     * @param trustedTools allowlist names; {@code null} clears to empty
     */
    public void setTrustedTools(List<String> trustedTools) {
        this.trustedTools = trustedTools == null ? new ArrayList<>() : new ArrayList<>(trustedTools);
    }
}
