/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm.schema;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cross-layer protocol constants describing where a conversation message came from.
 *
 * <p>Runtime-internal messages (steering instructions, multimodal tool results, compression memory
 * blocks and skill outputs) are appended to conversation history with {@code role=user} so that
 * the model reads them, but they are not genuine user turns. Such messages carry
 * {@code metadata["message_origin"]} with a non-{@link #REAL_USER} value so that every consumer
 * can distinguish them from real user input in one consistent way.</p>
 */
public final class ContextMessageOrigin {
    /** Metadata key holding the message origin marker. */
    public static final String METADATA_KEY = "message_origin";
    /** Origin value of genuine user input. */
    public static final String REAL_USER = "user";
    /** Origin value of an in-loop steering instruction injected as a user message. */
    public static final String STEERING = "steering";
    /** Origin value of multimodal tool results wrapped as a user message. */
    public static final String TOOL_RESULT = "tool_result";
    /** Origin value of compressor memory blocks written back as a user message. */
    public static final String MEMORY_BLOCK = "memory_block";
    /** Origin value of full-compaction state/placeholder user messages. */
    public static final String COMPACT_STATE = "compact_state";
    /** Origin value of multimodal skill read results wrapped as a user message. */
    public static final String SKILL_OUTPUT = "skill_output";
    /** Origin value of workflow/intent nodes writing rendered instructions into shared history. */
    public static final String WORKFLOW_INSTRUCTION = "workflow_instruction";
    /** Origin value of multi-agent coordination messages injected into a teammate or master history. */
    public static final String INTERNAL_MESSAGE = "internal_message";

    /** Name used by {@code MultimodalSkillReadRail} for synthetic skill result messages. */
    public static final String MULTIMODAL_SKILL_MESSAGE_NAME = "multimodal_skill";

    /**
     * Content prefixes of runtime-internal user messages produced before origin tagging existed.
     * Used only as a conservative fallback when a message has no {@link #METADATA_KEY} entry.
     */
    public static final List<String> LEGACY_SYNTHETIC_PREFIXES = List.of(
            "[STEERING] ",
            "[CURRENT_ROUND_MEMORY_BLOCK]",
            "[ROUND_LEVEL_MEMORY_BLOCK]",
            "[DIALOGUE_MEMORY_BLOCK]",
            "[FULL_COMPACT_STATE]",
            "[WORKER REPORT ",
            "[EVENT BATCH ",
            "This session is being continued from a previous conversation that ran out of context.",
            "Earlier conversation has been replaced with the session memory file."
    );

    private ContextMessageOrigin() {
    }

    /**
     * Marks {@code message} as runtime-internal with the given origin kind.
     *
     * @param message target message, may be {@code null}
     * @param kind    origin kind, any non-{@link #REAL_USER} constant
     * @param <T>     message type
     * @return the same message for chaining
     */
    public static <T extends BaseMessage> T markSynthetic(T message, String kind) {
        return withOrigin(message, kind == null ? STEERING : kind);
    }

    /**
     * Explicitly marks {@code message} as genuine user input, overriding legacy prefix heuristics.
     *
     * @param message target message, may be {@code null}
     * @param <T>     message type
     * @return the same message for chaining
     */
    public static <T extends BaseMessage> T markRealUser(T message) {
        return withOrigin(message, REAL_USER);
    }

    private static <T extends BaseMessage> T withOrigin(T message, String kind) {
        if (message == null) {
            return null;
        }
        Map<String, Object> metadata = message.getMetadata() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(message.getMetadata());
        metadata.put(METADATA_KEY, kind);
        message.setMetadata(metadata);
        return message;
    }

    /**
     * @return {@code true} when the message explicitly carries a non-real-user origin marker
     */
    public static boolean isSynthetic(BaseMessage message) {
        if (message == null) {
            return false;
        }
        Object origin = origin(message);
        return origin != null && !REAL_USER.equals(origin);
    }

    /**
     * @return the explicit origin marker of the message, or {@code null} when absent
     */
    public static String origin(BaseMessage message) {
        Map<String, Object> metadata = message.getMetadata();
        if (metadata == null) {
            return null;
        }
        Object value = metadata.get(METADATA_KEY);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }
}
