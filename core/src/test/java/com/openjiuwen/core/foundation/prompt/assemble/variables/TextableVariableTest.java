/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.prompt.assemble.variables;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Mirrors Python's string placeholder formatting in
 * {@code openjiuwen/core/foundation/prompt/assemble/variables/textable.py}.
 */
class TextableVariableTest {

    @Test
    void formatsNestedPlaceholdersFromMapsAndObjects() {
        TextableVariable variable = new TextableVariable(
                "Hello {{user.name}}, active={{user.active}}, count={{count}}"
        );

        Object result = variable.eval(Map.of(
                "user", new Person("Ada", true),
                "count", 5
        ));

        assertThat(result).isEqualTo("Hello Ada, active=true, count=5");
    }

    @Test
    void formatsMultimodalContentListAsTextWithoutBase64() {
        TextableVariable variable = new TextableVariable("query={{query}}");
        List<Map<String, Object>> query = List.of(
                Map.of("type", "text", "text", "describe image"),
                Map.of("type", "image_url", "image_url", Map.of(
                        "url", "data:image/png;base64,U0VDUkVUX0lNQUdF")));

        Object result = variable.eval(Map.of("query", query));

        assertThat(result).isEqualTo("query=describe image");
        assertThat(String.valueOf(result)).doesNotContain("U0VDUkVUX0lNQUdF", "data:image/");
    }

    @Test
    void formatsMultimodalBaseMessageWithDumpStructureWithoutBase64() {
        TextableVariable variable = new TextableVariable("message={{message}}");
        BaseMessage message = new BaseMessage();
        message.setRole("user");
        message.setContent(List.of(
                Map.of("type", "text", "text", "describe image"),
                Map.of("type", "image_url", "image_url", Map.of(
                        "url", "data:image/png;base64,U0VDUkVUX0lNQUdF"))));

        Object result = variable.eval(Map.of("message", message));

        assertThat(String.valueOf(result))
                .contains("role=user", "content=describe image")
                .doesNotContain("U0VDUkVUX0lNQUdF", "data:image/");
    }

    @Test
    void textizesBareMediaContentListWithoutBase64() {
        TextableVariable variable = new TextableVariable("query={{query}}");
        List<Map<String, Object>> query = List.of(
                Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF"));

        Object result = variable.eval(Map.of("query", query));

        assertThat(String.valueOf(result)).doesNotContain("U0VDUkVUX0lNQUdF", "data:image/");
    }

    @Test
    void formatsMixedTextAndMediaListWithoutBase64() {
        TextableVariable variable = new TextableVariable("query={{query}}");
        List<Object> query = List.of(
                "describe image",
                Map.of("type", "image_url", "image_url", Map.of(
                        "url", "data:image/png;base64,U0VDUkVUX0lNQUdF")));

        Object result = variable.eval(Map.of("query", query));

        assertThat(String.valueOf(result))
                .isEqualTo("query=describe image")
                .doesNotContain("U0VDUkVUX0lNQUdF", "data:image/");
    }

    @Test
    void textizesNestedMediaWrapperWithoutBase64() {
        TextableVariable variable = new TextableVariable("query={{query}}");
        Map<String, Object> media = Map.of("image_url",
                Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF"));

        Object result = variable.eval(Map.of("query", List.of("caption", media)));

        assertThat(String.valueOf(result))
                .isEqualTo("query=caption")
                .doesNotContain("U0VDUkVUX0lNQUdF", "data:image/");
    }

    @Test
    void keepsStructuredMapWithTextFieldUntruncated() {
        TextableVariable variable = new TextableVariable("value={{value}}");
        Map<String, Object> businessMap = new java.util.LinkedHashMap<>();
        businessMap.put("text", "hello");
        businessMap.put("id", 1);

        Object result = variable.eval(Map.of("value", businessMap));

        assertThat(String.valueOf(result)).contains("text=hello", "id=1");
    }

    @Test
    void formatsMessageListWithMultimodalContentWithoutBase64() {
        TextableVariable variable = new TextableVariable("history={{history}}");
        BaseMessage message = new BaseMessage();
        message.setRole("user");
        message.setContent(List.of(
                Map.of("type", "text", "text", "describe image"),
                Map.of("type", "image_url", "image_url", Map.of(
                        "url", "data:image/png;base64,U0VDUkVUX0lNQUdF"))));

        Object result = variable.eval(Map.of("history", List.of(message)));

        assertThat(String.valueOf(result))
                .contains("role=user", "content=describe image")
                .doesNotContain("U0VDUkVUX0lNQUdF", "data:image/");
    }

    private record Person(String name, boolean active) {
    }
}
