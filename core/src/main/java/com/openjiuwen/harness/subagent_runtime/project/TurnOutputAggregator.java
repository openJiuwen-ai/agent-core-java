/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.project;

import com.openjiuwen.harness.subagent_runtime.ChunkViews;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Aggregates a subagent turn's final output from stream chunks.
 *
 * <p>Mirrors {@code TurnOutputAggregator} in
 * {@code openjiuwen/harness/subagent_runtime/stream_output.py}. {@code llm_output} and
 * {@code llm_reasoning} append to separate buffers; {@code answer} sets the authoritative result
 * type and, when it carries a String {@code output}, overrides everything accumulated so far.</p>
 *
 * @since 0.1.19
 */
public final class TurnOutputAggregator {

    private static final String CHUNK_LLM_OUTPUT = "llm_output";
    private static final String CHUNK_LLM_REASONING = "llm_reasoning";
    private static final String CHUNK_ANSWER = "answer";
    private static final String RESULT_TYPE_ERROR = "error";

    private final List<String> parts = new ArrayList<>();
    private final List<String> reasoningParts = new ArrayList<>();
    private String answer;
    private String resultType;

    /**
     * Consumes one streamed chunk.
     *
     * @param chunk chunk from the subagent stream, may be {@code null} or an unexpected shape
     */
    public void consume(Object chunk) {
        String chunkType = ChunkViews.typeOf(chunk);
        Map<String, Object> payload = ChunkViews.payloadOf(chunk);
        if (chunkType == null || payload.isEmpty()) {
            return;
        }
        if (CHUNK_LLM_OUTPUT.equals(chunkType)) {
            if (payload.get("content") instanceof String content) {
                parts.add(content);
            }
            return;
        }
        if (CHUNK_LLM_REASONING.equals(chunkType)) {
            if (payload.get("content") instanceof String content) {
                reasoningParts.add(content);
            }
            return;
        }
        if (CHUNK_ANSWER.equals(chunkType)) {
            Object declaredType = payload.get("result_type");
            if (declaredType != null && !String.valueOf(declaredType).isBlank()) {
                resultType = String.valueOf(declaredType);
            }
            Object output = payload.get("output");
            if (output instanceof String text) {
                answer = text;
                return;
            }
            if (payload.get("content") instanceof String content) {
                parts.add(content);
            }
        }
    }

    /**
     * Returns the final turn output: the {@code answer} payload when present, otherwise the
     * concatenated {@code llm_output} parts.
     *
     * @return turn output, never {@code null}
     */
    public String output() {
        if (answer != null) {
            return answer;
        }
        return String.join("", parts);
    }

    /**
     * Returns the concatenated reasoning text.
     *
     * @return reasoning text, never {@code null}
     */
    public String reasoningText() {
        return String.join("", reasoningParts);
    }

    /**
     * Reports whether the stream declared an error result.
     *
     * @return {@code true} when {@code result_type} was {@code error}
     */
    public boolean isError() {
        return RESULT_TYPE_ERROR.equals(resultType);
    }
}
