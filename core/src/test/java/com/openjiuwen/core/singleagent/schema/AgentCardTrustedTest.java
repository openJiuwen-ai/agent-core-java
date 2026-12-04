/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.schema;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/**
 * Three-state trusted declaration on {@link AgentCard} (FEAT-070).
 *
 * <p>Verifies the null/TRUE/FALSE states and JSON round-trip compatibility
 * with legacy agent cards that carry no trusted field.</p>
 */
class AgentCardTrustedTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void trusted_default_isUndeclared() {
        AgentCard card = AgentCard.builder().id("a1").name("researcher").description("d").build();

        assertThat(card.getTrusted()).isNull();
    }

    @Test
    void trusted_builderAndSetter_coverThreeStates() {
        AgentCard trusted = AgentCard.builder().id("a1").name("a").description("d")
                .trusted(Boolean.TRUE).build();
        AgentCard distrusted = AgentCard.builder().id("a2").name("b").description("d")
                .trusted(Boolean.FALSE).build();

        assertThat(trusted.getTrusted()).isTrue();
        assertThat(distrusted.getTrusted()).isFalse();

        AgentCard setterCard = AgentCard.builder().id("a3").name("c").description("d").build();
        setterCard.setTrusted(Boolean.FALSE);
        assertThat(setterCard.getTrusted()).isFalse();
    }

    @Test
    void trusted_serialization_omitsFieldWhenNull() throws Exception {
        AgentCard card = AgentCard.builder().id("a1").name("researcher").description("d").build();

        String json = MAPPER.writeValueAsString(card);

        assertThat(json).doesNotContain("trusted");
    }

    @Test
    void trusted_legacyJson_withoutField_deserializesToNull() throws Exception {
        String legacyJson = "{\"id\":\"a1\",\"name\":\"legacy_agent\",\"description\":\"d\"}";

        AgentCard card = MAPPER.readValue(legacyJson, AgentCard.class);

        assertThat(card.getTrusted()).isNull();
    }

    @Test
    void trusted_explicitValues_roundTrip() throws Exception {
        AgentCard card = AgentCard.builder().id("a1").name("researcher").description("d")
                .trusted(Boolean.TRUE).build();

        String json = MAPPER.writeValueAsString(card);
        AgentCard restored = MAPPER.readValue(json, AgentCard.class);

        assertThat(restored.getTrusted()).isTrue();
    }
}
