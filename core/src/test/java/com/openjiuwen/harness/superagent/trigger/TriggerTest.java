/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TriggerTest {

    private static final Instant NOW = Instant.parse("2026-11-18T10:00:00Z");

    @Test
    void appliesDefaultsForOptionalFields() {
        Trigger trigger = new Trigger("t-1", "im.feishu", TriggerKind.IM_MESSAGE, NOW, thread(),
                null, null, null, null, null);

        assertThat(trigger.actor()).isEqualTo(Trigger.Actor.unknown());
        assertThat(trigger.content()).isEmpty();
        assertThat(trigger.attributes()).isEmpty();
        assertThat(trigger.provenance()).isEqualTo(Trigger.Provenance.untrusted());
        assertThat(trigger.dedupKey()).isEqualTo("t-1");
    }

    @Test
    void dedupKeyFallsBackToTriggerIdentifier() {
        Trigger blank = triggerWithDedupKey("  ");
        Trigger explicit = triggerWithDedupKey("  evt-7  ");

        assertThat(blank.dedupKey()).isEqualTo("t-1");
        assertThat(explicit.dedupKey()).isEqualTo("evt-7");
    }

    @Test
    void trimsIdentifierFields() {
        Trigger trigger = new Trigger("  t-1  ", "  im.feishu  ", TriggerKind.IM_MESSAGE, NOW,
                new Trigger.ThreadRef(" im ", " thread-9 ", false),
                new Trigger.Actor(" alice ", "Alice", false),
                List.of(Trigger.ContentPart.text("hello")),
                Map.of(),
                new Trigger.Provenance(TrustLevel.TRUSTED_OWNER, " ws ", List.of(), null),
                null);

        assertThat(trigger.triggerId()).isEqualTo("t-1");
        assertThat(trigger.sourceId()).isEqualTo("im.feishu");
        assertThat(trigger.thread()).isEqualTo(new Trigger.ThreadRef("im", "thread-9", false));
        assertThat(trigger.actor().id()).isEqualTo("alice");
        assertThat(trigger.provenance().transport()).isEqualTo("ws");
    }

    @Test
    void rejectsMissingRequiredFields() {
        assertThatThrownBy(() -> new Trigger(" ", "im.feishu", TriggerKind.IM_MESSAGE, NOW, thread(),
                null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("triggerId");
        assertThatThrownBy(() -> new Trigger("t-1", null, TriggerKind.IM_MESSAGE, NOW, thread(),
                null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourceId");
        assertThatThrownBy(() -> new Trigger("t-1", "im.feishu", null, NOW, thread(),
                null, null, null, null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("kind");
        assertThatThrownBy(() -> new Trigger("t-1", "im.feishu", TriggerKind.IM_MESSAGE, null, thread(),
                null, null, null, null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("occurredAt");
        assertThatThrownBy(() -> new Trigger("t-1", "im.feishu", TriggerKind.IM_MESSAGE, NOW, null,
                null, null, null, null, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("thread");
    }

    @Test
    void rejectsBlankNestedIdentifiers() {
        assertThatThrownBy(() -> new Trigger.ThreadRef(" ", "thread-9", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("thread type");
        assertThatThrownBy(() -> new Trigger.ThreadRef("im", "", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("thread id");
        assertThatThrownBy(() -> new Trigger.Actor(" ", "Alice", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("actor id");
        assertThatThrownBy(() -> new Trigger.ContentPart(" ", "hello", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content kind");
    }

    @Test
    void copiesContentAndAttributes() {
        List<Trigger.ContentPart> content = new ArrayList<>();
        content.add(Trigger.ContentPart.text("hello"));
        Map<String, Object> attributes = new HashMap<>();
        attributes.put("mention", true);

        Trigger trigger = new Trigger("t-1", "im.feishu", TriggerKind.IM_MESSAGE, NOW, thread(),
                new Trigger.Actor("alice", "Alice", false), content, attributes,
                new Trigger.Provenance(TrustLevel.TRUSTED_OWNER, "ws", List.of(), null), null);

        content.add(Trigger.ContentPart.text("later"));
        attributes.put("extra", "value");

        assertThat(trigger.content()).hasSize(1);
        assertThat(trigger.attributes()).containsOnlyKeys("mention");
        assertThatThrownBy(() -> trigger.content().add(Trigger.ContentPart.text("later")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> trigger.attributes().put("extra", "value"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void contentPartsOfferTextFactory() {
        Trigger.ContentPart part = Trigger.ContentPart.text("hello");

        assertThat(part.kind()).isEqualTo("text");
        assertThat(part.text()).isEqualTo("hello");
        assertThat(part.mediaRef()).isNull();
    }

    @Test
    void threadRefKeyJoinsTypeAndId() {
        assertThat(new Trigger.ThreadRef("im", "thread-9", true).key()).isEqualTo("im:thread-9");
    }

    @Test
    void provenanceDefaultsToUntrustedExternal() {
        Trigger.Provenance provenance = new Trigger.Provenance(null, null, null, null);

        assertThat(provenance.trust()).isEqualTo(TrustLevel.UNTRUSTED_EXTERNAL);
        assertThat(provenance.transport()).isEmpty();
        assertThat(provenance.hops()).isEmpty();
        assertThat(provenance.signature()).isNull();
    }

    @Test
    void trustLevelsDescendFromOwnerToExternal() {
        assertThat(TrustLevel.values()).containsExactly(TrustLevel.TRUSTED_OWNER,
                TrustLevel.TRUSTED_INTERNAL, TrustLevel.UNTRUSTED_EXTERNAL);
    }

    @ParameterizedTest
    @EnumSource(TriggerKind.class)
    void retainsEverySupportedKind(TriggerKind kind) {
        Trigger trigger = new Trigger("t-1", "im.feishu", kind, NOW, thread(), null, null, null, null, null);

        assertThat(trigger.kind()).isEqualTo(kind);
    }

    private static Trigger triggerWithDedupKey(String dedupKey) {
        return new Trigger("t-1", "im.feishu", TriggerKind.IM_MESSAGE, NOW, thread(), null, null, null, null,
                dedupKey);
    }

    private static Trigger.ThreadRef thread() {
        return new Trigger.ThreadRef("im", "thread-9", true);
    }
}
