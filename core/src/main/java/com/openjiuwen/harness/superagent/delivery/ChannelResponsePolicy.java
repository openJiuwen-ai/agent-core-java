/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.delivery;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Shapes outbound text for the target channel.
 *
 * <p>This is the last mile: the model is never trusted to respect channel
 * limits. IM text is truncated here, not by prompt instruction.</p>
 *
 * @since 0.1.17
 */
public final class ChannelResponsePolicy {

    /** Default word cap for instant messaging channels. */
    public static final int DEFAULT_IM_MAX_WORDS = 100;

    /** Suffix appended when IM text is truncated. */
    public static final String TRUNCATION_SUFFIX = "…（详情见任务）";

    /** Output styles. */
    public enum Style {
        IM_BRIEF,
        STRUCTURED,
        FULL,
        JSON
    }

    private final int imMaxWords;
    private final Map<String, Style> overrides;

    public ChannelResponsePolicy() {
        this(DEFAULT_IM_MAX_WORDS, Map.of());
    }

    public ChannelResponsePolicy(int imMaxWords, Map<String, Style> overrides) {
        if (imMaxWords <= 0) {
            throw new IllegalArgumentException("imMaxWords must be positive");
        }
        this.imMaxWords = imMaxWords;
        this.overrides = overrides == null ? Map.of() : Map.copyOf(overrides);
    }

    /**
     * Resolve the style for a channel.
     *
     * @param channelId channel identifier
     * @return configured override, otherwise a heuristic by channel name
     */
    public Style styleFor(String channelId) {
        String key = channelId == null ? "" : channelId.toLowerCase(Locale.ROOT);
        Style configured = overrides.get(key);
        if (configured != null) {
            return configured;
        }
        if (key.contains("im") || key.contains("feishu") || key.contains("wechat")) {
            return Style.IM_BRIEF;
        }
        if (key.contains("pr") || key.contains("mail") || key.contains("issue")) {
            return Style.STRUCTURED;
        }
        if (key.contains("ci")) {
            return Style.JSON;
        }
        return Style.FULL;
    }

    /**
     * Apply the style to the text.
     *
     * @param text raw text
     * @param style target style
     * @return shaped text, never {@code null}
     */
    public String shape(String text, Style style) {
        Objects.requireNonNull(style, "style must not be null");
        String value = text == null ? "" : text.strip();
        if (style != Style.IM_BRIEF) {
            return value;
        }
        String[] words = value.split("\\s+");
        if (words.length <= imMaxWords) {
            return value;
        }
        StringBuilder out = new StringBuilder();
        for (int index = 0; index < imMaxWords; index++) {
            if (index > 0) {
                out.append(' ');
            }
            out.append(words[index]);
        }
        return out.append(TRUNCATION_SUFFIX).toString();
    }
}
