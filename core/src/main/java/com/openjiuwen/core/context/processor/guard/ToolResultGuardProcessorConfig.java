/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Configuration of {@link ToolResultGuardProcessor}.
 *
 * <p>{@code enabled} and {@code timeoutMs} are plain values carried by the
 * {@code context_processors} JSON path. {@code trustedLookup} is a code
 * object injected by the assembling host (harness rail wiring or direct
 * construction); it is excluded from JSON serialization. When the lookup is
 * absent, the matching resolution returns undeclared: the host allowlist
 * then decides the exemption alone, so an empty allowlist keeps the
 * fail-closed direction (everything guarded).</p>
 *
 * @since 2026-12-04
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class ToolResultGuardProcessorConfig {
    /** Master switch: {@code false} short-circuits the whole pipeline. */
    private boolean isEnabled = true;

    /** Timeout of one guard-hook invocation in milliseconds. */
    private long timeoutMs = 2000L;

    /** Resolves a tool name to its trusted declaration; null-safe. */
    @JsonIgnore
    private Function<String, Boolean> trustedLookup;

    /** Guard hook carried by the assembling host; survives in-memory config passing. */
    @JsonIgnore
    private ToolResultGuardHook guardHook;

    /**
     * Host exemption allowlist (tool names): decides undeclared tools alone,
     * dual-validates {@code TRUE} declarations, never overrides {@code FALSE}.
     */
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
     * Sets the name-to-trusted lookup function reading tool cards.
     *
     * @param trustedLookup lookup function; {@code null} keeps everything undeclared
     */
    public void setTrustedLookup(Function<String, Boolean> trustedLookup) {
        this.trustedLookup = trustedLookup;
    }

    /**
     * Returns the guard hook carried by the assembling host.
     *
     * @return guard hook or {@code null} when not set
     */
    public ToolResultGuardHook getGuardHook() {
        return guardHook;
    }

    /**
     * Sets the guard hook; injected by the assembling host (e.g. DeepAgent),
     * survives in-memory config passing to every processor instance.
     *
     * @param guardHook guard hook; {@code null} means no hook in config
     */
    public void setGuardHook(ToolResultGuardHook guardHook) {
        this.guardHook = guardHook;
    }

    /**
     * Returns the host exemption allowlist.
     *
     * @return allowlist of tool names; empty means everything is guarded
     */
    public List<String> getTrustedTools() {
        return trustedTools;
    }

    /**
     * Sets the host exemption allowlist: a name in this list exempts an
     * undeclared tool on its own and completes the dual validation for a
     * {@code TRUE} card declaration; a {@code FALSE} declaration is never
     * exempted.
     *
     * @param trustedTools allowlist names; {@code null} clears to empty
     */
    public void setTrustedTools(List<String> trustedTools) {
        this.trustedTools = trustedTools == null ? new ArrayList<>() : new ArrayList<>(trustedTools);
    }
}
