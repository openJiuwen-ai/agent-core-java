/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.workflow.component;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

class TemplateUtilsTest {

    @Test
    void renderTemplateTextizesMultimodalContentPartsWithoutBase64() {
        List<Map<String, Object>> query = List.of(
                Map.of("type", "text", "text", "describe image"),
                Map.of("type", "image_url", "image_url", Map.of(
                        "url", "data:image/png;base64,U0VDUkVUX0lNQUdF")));

        String rendered = TemplateUtils.renderTemplate("query={{query}}", Map.of("query", query));

        assertThat(rendered).isEqualTo("query=describe image");
        assertThat(rendered).doesNotContain("U0VDUkVUX0lNQUdF", "data:image/");
    }

    @Test
    void renderTemplateTextizesMixedTextAndMediaListWithoutBase64() {
        List<Object> query = List.of(
                "describe image",
                Map.of("image_url", Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF")));

        String rendered = TemplateUtils.renderTemplate("query={{query}}", Map.of("query", query));

        assertThat(rendered).isEqualTo("query=describe image");
        assertThat(rendered).doesNotContain("U0VDUkVUX0lNQUdF", "data:image/");
    }

    @Test
    void renderTemplateTextizesSingleTextContentMap() {
        String rendered = TemplateUtils.renderTemplate("value={{value}}",
                Map.of("value", Map.of("type", "text", "text", "plain text")));

        assertThat(rendered).isEqualTo("value=plain text");
    }

    @Test
    void renderTemplateKeepsStructuredMapWithTextField() {
        java.util.Map<String, Object> businessMap = new java.util.LinkedHashMap<>();
        businessMap.put("text", "hello");
        businessMap.put("id", 1);

        String rendered = TemplateUtils.renderTemplate("value={{value}}", Map.of("value", businessMap));

        assertThat(rendered).contains("text=hello", "id=1");
    }
}
