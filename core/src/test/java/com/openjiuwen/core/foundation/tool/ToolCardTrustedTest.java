/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.tool;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Trusted declaration on {@link ToolCard}: the card-side verdict
 * {@code getTrusted()} plus the JSON boundary rules.
 *
 * <p>Card-side verdict: undeclared or declared TRUE → no veto; declared
 * FALSE or declared without a value → hard veto. JSON boundary: an absent
 * key never invokes the setter (undeclared); a present key with any value
 * (null included) declares the attribute. Round-trip and equals coverage
 * included.</p>
 */
class ToolCardTrustedTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void trusted_defaultUndeclared_cardDoesNotVeto() {
        ToolCard card = ToolCard.builder().id("t1").name("read_file").description("reads").build();

        assertThat(card.getTrusted()).isTrue();
    }

    @Test
    void trusted_builderTrueFalseAndEmpty_coverVerdict() {
        assertThat(builderCard(Boolean.TRUE).getTrusted()).isTrue();
        assertThat(builderCard(Boolean.FALSE).getTrusted()).isFalse();
        assertThat(builderCard(null).getTrusted()).isFalse();
    }

    @Test
    void trusted_setterMarksDeclared_emptyValueVetoes() {
        ToolCard card = ToolCard.builder().id("t1").name("a").description("d").build();
        card.setTrusted(null);

        assertThat(card.getTrusted()).isFalse();
    }

    @Test
    void trusted_jsonAbsentKey_staysUndeclared() throws Exception {
        String legacyJson = "{\"id\":\"t1\",\"name\":\"legacy_tool\",\"description\":\"d\"}";

        ToolCard card = MAPPER.readValue(legacyJson, ToolCard.class);

        assertThat(card.getTrusted()).isTrue();
    }

    @Test
    void trusted_jsonExplicitNull_declaredEmptyVetoes() throws Exception {
        String json = "{\"id\":\"t1\",\"name\":\"web_search\",\"description\":\"d\",\"trusted\":null}";

        ToolCard card = MAPPER.readValue(json, ToolCard.class);

        assertThat(card.getTrusted()).isFalse();
    }

    @Test
    void trusted_jsonBlankText_declaredEmptyVetoes() throws Exception {
        String json = "{\"id\":\"t1\",\"name\":\"web_search\",\"description\":\"d\",\"trusted\":\"\"}";

        ToolCard card = MAPPER.readValue(json, ToolCard.class);

        assertThat(card.getTrusted()).isFalse();
    }

    @Test
    void trusted_jsonDeclaredEmpty_survivesRoundTrip() throws Exception {
        ToolCard card = MAPPER.readValue(
                "{\"id\":\"t1\",\"name\":\"web_search\",\"description\":\"d\",\"trusted\":null}", ToolCard.class);
        assertThat(card.getTrusted()).isFalse();

        String json = MAPPER.writeValueAsString(card);

        // The declaration rides the trustedDeclared key; the veto survives.
        assertThat(json).contains("\"trustedDeclared\":true");
        assertThat(json).doesNotContain("\"trusted\":");
        ToolCard restored = MAPPER.readValue(json, ToolCard.class);
        assertThat(restored.getTrusted()).isFalse();
    }

    @Test
    void trusted_jsonFlagAlone_marksDeclaredEmpty() throws Exception {
        ToolCard card = MAPPER.readValue(
                "{\"id\":\"t1\",\"name\":\"web_search\",\"description\":\"d\",\"trustedDeclared\":true}",
                ToolCard.class);

        assertThat(card.getTrusted()).isFalse();
    }

    @Test
    void trusted_jsonContradictoryKeys_keepVeto() throws Exception {
        // "trusted": false declares (the setter flips the flag); the false
        // flag key cannot remove it — OR semantics, order independent.
        ToolCard card = MAPPER.readValue(
                "{\"id\":\"t1\",\"name\":\"web_search\",\"description\":\"d\",\"trusted\":false,"
                        + "\"trustedDeclared\":false}", ToolCard.class);

        assertThat(card.getTrusted()).isFalse();
    }

    @Test
    void trusted_jsonExplicitValues_mapToVerdict() throws Exception {
        ToolCard trusted = MAPPER.readValue(jsonWith("true"), ToolCard.class);
        ToolCard distrusted = MAPPER.readValue(jsonWith("false"), ToolCard.class);

        assertThat(trusted.getTrusted()).isTrue();
        assertThat(distrusted.getTrusted()).isFalse();
    }

    @Test
    void trusted_serialization_omitsUndeclaredWritesExplicit() throws Exception {
        ToolCard undeclared = ToolCard.builder().id("t1").name("a").description("d")
                .inputParams(Map.of()).build();
        ToolCard trusted = ToolCard.builder().id("t1").name("b").description("d")
                .trusted(Boolean.TRUE).inputParams(Map.of()).build();

        assertThat(MAPPER.writeValueAsString(undeclared)).doesNotContain("trusted");
        assertThat(MAPPER.writeValueAsString(trusted)).contains("\"trusted\":true");
    }

    @Test
    void trusted_explicitValues_roundTrip() throws Exception {
        ToolCard card = ToolCard.builder().id("t1").name("web_search").description("d")
                .trusted(Boolean.FALSE).inputParams(Map.of()).build();

        ToolCard restored = MAPPER.readValue(MAPPER.writeValueAsString(card), ToolCard.class);

        assertThat(restored.getTrusted()).isFalse();
        assertThat(restored).isEqualTo(card);
    }

    @Test
    void trusted_participatesInEquals() {
        ToolCard undeclared = ToolCard.builder().id("t1").name("a").description("d")
                .inputParams(Map.of()).build();
        ToolCard declaredEmpty = ToolCard.builder().id("t1").name("a").description("d")
                .trusted(null).inputParams(Map.of()).build();
        ToolCard declaredTrue = ToolCard.builder().id("t1").name("a").description("d")
                .trusted(Boolean.TRUE).inputParams(Map.of()).build();

        assertThat(undeclared).isNotEqualTo(declaredEmpty);
        assertThat(declaredEmpty).isNotEqualTo(declaredTrue);
        assertThat(undeclared).isEqualTo(ToolCard.builder().id("t1").name("a").description("d")
                .inputParams(Map.of()).build());
    }

    private static ToolCard builderCard(Boolean trusted) {
        return ToolCard.builder().id("t1").name("a").description("d").trusted(trusted).build();
    }

    private static String jsonWith(String trustedValue) {
        return "{\"id\":\"t1\",\"name\":\"web_search\",\"description\":\"d\",\"trusted\":" + trustedValue + "}";
    }
}
