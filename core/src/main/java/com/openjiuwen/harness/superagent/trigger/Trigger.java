/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.trigger;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One environment event entering the super agent inbox.
 *
 * <p>Triggers carry three facts beyond their content: who produced them, which
 * thread they belong to, and how much they can be trusted.</p>
 *
 * @param triggerId stable identifier; also used as the dedup default
 * @param sourceId transport source identifier, e.g. {@code im.feishu}
 * @param kind event kind
 * @param occurredAt time the event happened at the source
 * @param thread thread the event belongs to
 * @param actor sender identity
 * @param content ordered content parts; at least one part is required
 * @param attributes transport-specific attributes carried without interpretation
 * @param provenance trust and transport metadata
 * @param dedupKey idempotency key; defaults to {@code triggerId} when blank
 * @since 0.1.17
 */
public record Trigger(
        String triggerId,
        String sourceId,
        TriggerKind kind,
        Instant occurredAt,
        ThreadRef thread,
        Actor actor,
        List<ContentPart> content,
        Map<String, Object> attributes,
        Provenance provenance,
        String dedupKey) {

    public Trigger {
        triggerId = requireText(triggerId, "triggerId");
        sourceId = requireText(sourceId, "sourceId");
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
        Objects.requireNonNull(thread, "thread must not be null");
        actor = actor == null ? Actor.unknown() : actor;
        content = content == null ? List.of() : List.copyOf(content);
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
        provenance = provenance == null ? Provenance.untrusted() : provenance;
        dedupKey = dedupKey == null || dedupKey.isBlank() ? triggerId : dedupKey.strip();
    }

    /** Thread a trigger belongs to. */
    public record ThreadRef(String type, String id, boolean isGroup) {
        public ThreadRef {
            type = requireText(type, "thread type");
            id = requireText(id, "thread id");
        }

        /**
         * Stable lookup key of this thread inside its type.
         *
         * @return {@code type + ":" + id}
         */
        public String key() {
            return type + ":" + id;
        }
    }

    /** Sender identity. */
    public record Actor(String id, String displayName, boolean isBot) {
        public Actor {
            id = requireText(id, "actor id");
        }

        /**
         * Placeholder identity for triggers without a usable sender.
         *
         * @return the unknown actor with a blank display name
         */
        public static Actor unknown() {
            return new Actor("unknown", "unknown", true);
        }
    }

    /** Content part; media stays by reference and never inline. */
    public record ContentPart(String kind, String text, String mediaRef) {
        public ContentPart {
            kind = requireText(kind, "content kind");
        }

        /**
         * Build a plain-text part.
         *
         * @param value text content
         * @return the text content part
         */
        public static ContentPart text(String value) {
            return new ContentPart("text", value, null);
        }
    }

    /** Trust and transport metadata. */
    public record Provenance(TrustLevel trust, String transport, List<String> hops, String signature) {
        public Provenance {
            trust = trust == null ? TrustLevel.UNTRUSTED_EXTERNAL : trust;
            transport = transport == null ? "" : transport;
            hops = hops == null ? List.of() : List.copyOf(hops);
        }

        /**
         * Build the default provenance for transports that provide no trust data.
         *
         * @return the untrusted-external provenance
         */
        public static Provenance untrusted() {
            return new Provenance(TrustLevel.UNTRUSTED_EXTERNAL, "", List.of(), null);
        }
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.strip();
    }
}
