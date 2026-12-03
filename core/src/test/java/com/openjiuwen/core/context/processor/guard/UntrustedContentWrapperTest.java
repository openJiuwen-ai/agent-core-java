/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Paired boundary-tag wrapping (FEAT-070 T2).
 */
class UntrustedContentWrapperTest {
    private static final Pattern ID_PATTERN =
            Pattern.compile("<<<START_UNTRUSTED_CONTENT id=([0-9a-f]{16})>>>.*<<<END_UNTRUSTED_CONTENT id=([0-9a-f]{16})>>>");

    private final UntrustedContentWrapper wrapper = new UntrustedContentWrapper();

    @Test
    void wrap_carriesNoticeSourceAndContent() {
        String wrapped = wrapper.wrap("报告正文", "web_search");

        assertThat(wrapped).startsWith("<<<START_UNTRUSTED_CONTENT id=");
        assertThat(wrapped).endsWith(">>>");
        assertThat(wrapped).contains(UntrustedContentWrapper.DEFAULT_SECURITY_NOTICE);
        assertThat(wrapped).contains("来源:web_search");
        assertThat(wrapped).contains("报告正文");
    }

    @Test
    void wrap_startAndEndShareSameId() {
        String wrapped = wrapper.wrap("content", "tool");

        Matcher matcher = ID_PATTERN.matcher(wrapped);
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.group(1)).isEqualTo(matcher.group(2));
    }

    @Test
    void wrap_idsAreIndependentPerWrapping() {
        Set<String> ids = new HashSet<>();
        for (int index = 0; index < 200; index++) {
            String wrapped = wrapper.wrap("content", "tool");
            Matcher matcher = ID_PATTERN.matcher(wrapped);
            assertThat(matcher.find()).isTrue();
            ids.add(matcher.group(1));
        }

        assertThat(ids).hasSize(200);
    }

    @Test
    void wrap_customNotice_overridesDefault() {
        UntrustedContentWrapper custom = new UntrustedContentWrapper("[外部数据]");

        String wrapped = custom.wrap("content", "tool");

        assertThat(wrapped).contains("[外部数据]");
        assertThat(wrapped).doesNotContain(UntrustedContentWrapper.DEFAULT_SECURITY_NOTICE);
    }

    @Test
    void wrap_nullToolName_omitsSourceSegment() {
        String wrapped = wrapper.wrap("content", null);

        assertThat(wrapped).doesNotContain("来源:");
    }
}
