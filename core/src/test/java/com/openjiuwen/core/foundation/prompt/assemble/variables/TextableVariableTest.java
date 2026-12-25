/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.prompt.assemble.variables;

import static org.assertj.core.api.Assertions.assertThat;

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

    private record Person(String name, boolean active) {
    }
}
