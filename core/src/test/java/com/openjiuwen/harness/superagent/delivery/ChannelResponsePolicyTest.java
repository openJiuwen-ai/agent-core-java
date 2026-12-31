/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.delivery;

import com.openjiuwen.harness.superagent.delivery.ChannelResponsePolicy.Style;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChannelResponsePolicyTest {

    private final ChannelResponsePolicy policy = new ChannelResponsePolicy();

    @ParameterizedTest
    @CsvSource({
            "im.feishu, IM_BRIEF",
            "wechat.bot, IM_BRIEF",
            "IM.FEISHU, IM_BRIEF",
            "github.pr, STRUCTURED",
            "email.mail, STRUCTURED",
            "jira.issue, STRUCTURED",
            "ci.summary, JSON",
            "web.console, FULL",
            "unknown, FULL"
    })
    void styleIsDerivedFromChannelName(String channelId, Style expected) {
        assertThat(policy.styleFor(channelId)).isEqualTo(expected);
    }

    @Test
    void nullChannelFallsBackToFullStyle() {
        assertThat(policy.styleFor(null)).isEqualTo(Style.FULL);
    }

    @Test
    void configuredOverrideWinsOverHeuristic() {
        ChannelResponsePolicy configured = new ChannelResponsePolicy(100, Map.of("im.ops", Style.JSON));

        assertThat(configured.styleFor("IM.OPS")).isEqualTo(Style.JSON);
        assertThat(configured.styleFor("im.other")).isEqualTo(Style.IM_BRIEF);
    }

    @Test
    void imBriefTruncatesBeyondDefaultWordCap() {
        String shaped = policy.shape(words(120), Style.IM_BRIEF);

        assertThat(shaped).endsWith(ChannelResponsePolicy.TRUNCATION_SUFFIX);
        assertThat(shaped).startsWith("word1 word2");
        assertThat(shaped).doesNotContain("word101");
        assertThat(shaped.split("\\s+")).hasSize(ChannelResponsePolicy.DEFAULT_IM_MAX_WORDS);
    }

    @Test
    void imBriefKeepsTextAtOrBelowWordCap() {
        assertThat(policy.shape("short message", Style.IM_BRIEF)).isEqualTo("short message");
        assertThat(policy.shape(words(ChannelResponsePolicy.DEFAULT_IM_MAX_WORDS), Style.IM_BRIEF))
                .isEqualTo(words(ChannelResponsePolicy.DEFAULT_IM_MAX_WORDS));
    }

    @Test
    void customWordCapIsApplied() {
        ChannelResponsePolicy limited = new ChannelResponsePolicy(3, Map.of());

        assertThat(limited.shape("one two three four five", Style.IM_BRIEF))
                .isEqualTo("one two three" + ChannelResponsePolicy.TRUNCATION_SUFFIX);
    }

    @Test
    void nonImStylesOnlyTrimText() {
        String text = "  " + words(150) + "  ";

        assertThat(policy.shape(text, Style.STRUCTURED)).isEqualTo(words(150));
        assertThat(policy.shape(text, Style.FULL)).isEqualTo(words(150));
        assertThat(policy.shape(text, Style.JSON)).isEqualTo(words(150));
    }

    @Test
    void nullTextBecomesEmpty() {
        assertThat(policy.shape(null, Style.IM_BRIEF)).isEmpty();
        assertThat(policy.shape(null, Style.FULL)).isEmpty();
    }

    @Test
    void nullStyleIsRejected() {
        assertThatThrownBy(() -> policy.shape("text", null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("style must not be null");
    }

    @Test
    void constructorRejectsNonPositiveWordCap() {
        assertThatThrownBy(() -> new ChannelResponsePolicy(0, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("imMaxWords must be positive");
        assertThatThrownBy(() -> new ChannelResponsePolicy(-5, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String words(int count) {
        StringBuilder text = new StringBuilder();
        for (int index = 1; index <= count; index++) {
            if (index > 1) {
                text.append(' ');
            }
            text.append("word").append(index);
        }
        return text.toString();
    }
}
