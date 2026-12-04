/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.tool;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Three-state trusted declaration on {@link ToolCard} (FEAT-070).
 *
 * <p>Verifies the null/TRUE/FALSE states, JSON round-trip compatibility with
 * legacy cards that carry no trusted field, and equals/hashCode coverage of
 * the new field.</p>
 */
class ToolCardTrustedTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void trusted_default_isUndeclared() {
        ToolCard card = ToolCard.builder().id("t1").name("read_file").description("reads").build();

        assertThat(card.getTrusted()).isNull();
    }

    @Test
    void trusted_setterAndBuilder_coverThreeStates() {
        ToolCard undeclared = ToolCard.builder().id("t1").name("a").description("d").build();
        ToolCard trusted = ToolCard.builder().id("t2").name("b").description("d").trusted(Boolean.TRUE).build();
        ToolCard distrusted = ToolCard.builder().id("t3").name("c").description("d").trusted(Boolean.FALSE).build();

        assertThat(undeclared.getTrusted()).isNull();
        assertThat(trusted.getTrusted()).isTrue();
        assertThat(distrusted.getTrusted()).isFalse();

        ToolCard setterCard = ToolCard.builder().id("t4").name("e").description("d").build();
        setterCard.setTrusted(Boolean.FALSE);
        assertThat(setterCard.getTrusted()).isFalse();
    }

    @Test
    void trusted_serialization_omitsFieldWhenNull() throws Exception {
        ToolCard card = ToolCard.builder().id("t1").name("read_file").description("d")
                .inputParams(Map.of()).build();

        String json = MAPPER.writeValueAsString(card);

        assertThat(json).doesNotContain("trusted");
    }

    @Test
    void trusted_serialization_writesExplicitValues() throws Exception {
        ToolCard card = ToolCard.builder().id("t1").name("web_search").description("d")
                .trusted(Boolean.TRUE).inputParams(Map.of()).build();

        String json = MAPPER.writeValueAsString(card);

        assertThat(json).contains("\"trusted\":true");
        ToolCard restored = MAPPER.readValue(json, ToolCard.class);
        assertThat(restored.getTrusted()).isTrue();
    }

    @Test
    void trusted_legacyJson_withoutField_deserializesToNull() throws Exception {
        String legacyJson = "{\"id\":\"t1\",\"name\":\"legacy_tool\",\"description\":\"d\"}";

        ToolCard card = MAPPER.readValue(legacyJson, ToolCard.class);

        assertThat(card.getTrusted()).isNull();
    }

    @Test
    void trusted_explicitFalse_roundTrips() throws Exception {
        ToolCard card = ToolCard.builder().id("t1").name("web_search").description("d")
                .trusted(Boolean.FALSE).inputParams(Map.of()).build();

        String json = MAPPER.writeValueAsString(card);
        ToolCard restored = MAPPER.readValue(json, ToolCard.class);

        assertThat(restored.getTrusted()).isFalse();
        assertThat(restored).isEqualTo(card);
    }

    @Test
    void trusted_participatesInEquals() {
        ToolCard left = ToolCard.builder().id("t1").name("a").description("d")
                .trusted(Boolean.TRUE).inputParams(Map.of()).build();
        ToolCard right = ToolCard.builder().id("t1").name("a").description("d")
                .trusted(Boolean.FALSE).inputParams(Map.of()).build();
        ToolCard same = ToolCard.builder().id("t1").name("a").description("d")
                .trusted(Boolean.TRUE).inputParams(Map.of()).build();

        assertThat(left).isNotEqualTo(right);
        assertThat(left).isEqualTo(same);
        assertThat(left.hashCode()).isEqualTo(same.hashCode());
    }
}
