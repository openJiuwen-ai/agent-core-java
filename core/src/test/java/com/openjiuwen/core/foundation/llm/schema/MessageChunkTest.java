/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.foundation.llm.schema;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Mirrors Python's tests for
 * {@code openjiuwen/core/foundation/llm/schema/message_chunk.py}.
 */
class MessageChunkTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void mergeParserContentHandlesNullsStringsListsAndDicts() {
        assertNull(MessageChunkMerge.mergeParserContent(null, null));
        assertEquals("right", MessageChunkMerge.mergeParserContent(null, "right"));
        assertEquals("left", MessageChunkMerge.mergeParserContent("left", null));
        assertEquals("leftright", MessageChunkMerge.mergeParserContent("left", "right"));
        assertEquals(List.of(1, 2, 3, 4), MessageChunkMerge.mergeParserContent(List.of(1, 2), List.of(3, 4)));
        assertEquals(Map.of("a", "1", "b", "2"), MessageChunkMerge.mergeParserContent(Map.of("a", "1"), Map.of("b", "2")));
        assertEquals(Map.of("key", "leftright"), MessageChunkMerge.mergeParserContent(Map.of("key", "left"), Map.of("key", "right")));
    }

    @Test
    void mergeDictsHandlesNestedCollectionsAndOverwrite() {
        assertEquals(Map.of("a", 1), MessageChunkMerge.mergeDicts(Map.of(), Map.of("a", 1)));
        assertEquals(Map.of("a", 1, "b", 2), MessageChunkMerge.mergeDicts(Map.of("a", 1), Map.of("b", 2)));
        assertEquals(Map.of("key", "leftright"), MessageChunkMerge.mergeDicts(Map.of("key", "left"), Map.of("key", "right")));
        assertEquals(Map.of("key", List.of(1, 2, 3, 4)),
                MessageChunkMerge.mergeDicts(Map.of("key", List.of(1, 2)), Map.of("key", List.of(3, 4))));
        assertEquals(
                Map.of("outer", Map.of("inner", "leftright")),
                MessageChunkMerge.mergeDicts(
                        Map.of("outer", Map.of("inner", "left")),
                        Map.of("outer", Map.of("inner", "right"))
                )
        );
        assertEquals(Map.of("key", 123), MessageChunkMerge.mergeDicts(Map.of("key", "string"), Map.of("key", 123)));
    }

    @Test
    void mergePydanticModelsMergesToolCallFields() {
        ToolCall left = ToolCall.builder().id("call_1").type("function").name("func").arguments("{").index(0).build();
        ToolCall right = ToolCall.builder().id("call_1").type("function").name("").arguments("\"x\": 1}").build();

        Object result = MessageChunkMerge.mergePydanticModels(left, right);

        assertInstanceOf(ToolCall.class, result);
        ToolCall merged = (ToolCall) result;
        assertEquals("call_1call_1", merged.getId());
        assertEquals("func", merged.getName());
        assertEquals("{\"x\": 1}", merged.getArguments());
        assertEquals(0, merged.getIndex());
    }

    @Test
    void assistantChunkMergeRetainsResponseModelAndLatestUsage() throws Exception {
        AssistantMessageChunk content = MAPPER.readValue(
                "{\"content\":\"answer\",\"response_model\":\"routed-model\"}", AssistantMessageChunk.class);
        AssistantMessageChunk usage = AssistantMessageChunk.builder()
                .usageMetadata(UsageMetadata.builder().inputTokens(0).outputTokens(1).build())
                .build();

        AssistantMessageChunk merged = content.merge(usage);

        assertEquals("routed-model", merged.modelDump().get("response_model"));
        assertEquals(0, merged.getUsageMetadata().getInputTokens());
        assertEquals(1, merged.getUsageMetadata().getOutputTokens());
    }

    @Test
    void assistantChunkMergePrefersLatestNonNullResponseModel() {
        AssistantMessageChunk earlier = AssistantMessageChunk.builder().responseModel("earlier-model").build();
        AssistantMessageChunk latest = AssistantMessageChunk.builder().responseModel("latest-model").build();

        AssistantMessageChunk merged = earlier.merge(latest).merge(AssistantMessageChunk.builder().build());

        assertEquals("latest-model", merged.getResponseModel());
    }

    @Test
    void lateToolNameWithDifferentIdStartsANewCall() {
        AssistantMessageChunk pending = toolFragment("first", "", "{");
        AssistantMessageChunk other = toolFragment("second", "lookup", "{}");
        AssistantMessageChunk completion = toolFragment("first", "summarize", "}");

        List<ToolCall> calls = pending.merge(other).merge(completion).getToolCalls();

        assertEquals(2, calls.size());
        assertEquals("first", calls.get(0).getId());
        assertEquals("summarize", calls.get(0).getName());
        assertEquals("{}", calls.get(0).getArguments());
        assertEquals("second", calls.get(1).getId());
        assertEquals("lookup", calls.get(1).getName());
        assertEquals("{}", calls.get(1).getArguments());
    }

    @Test
    void lateToolNameStillCompletesAnAnonymousCall() {
        AssistantMessageChunk pending = toolFragment("", "", "{");
        List<ToolCall> calls = pending.merge(toolFragment("first", "lookup", "}")).getToolCalls();

        assertEquals(1, calls.size());
        assertEquals("first", calls.get(0).getId());
        assertEquals("lookup", calls.get(0).getName());
        assertEquals("{}", calls.get(0).getArguments());
    }

    private static AssistantMessageChunk toolFragment(String id, String name, String arguments) {
        ToolCall call = ToolCall.builder().type("function").id(id).name(name).arguments(arguments).build();
        return AssistantMessageChunk.builder().role("assistant").toolCalls(List.of(call)).build();
    }

    @Test
    void assistantChunkMergeKeepsParallelCallsWithDistinctIndexesSeparate() {
        // Parallel tool calls whose fragments carry distinct indexes but no id
        // must not be merged into each other (issue: previous fallback merged
        // any id-less function fragment into the last call).
        AssistantMessageChunk left = AssistantMessageChunk.builder()
                .role("assistant")
                .toolCalls(List.of(ToolCall.builder().type("function").name("a").arguments("{").index(0).build()))
                .build();
        AssistantMessageChunk right = AssistantMessageChunk.builder()
                .role("assistant")
                .toolCalls(List.of(ToolCall.builder().type("function").name("b").arguments("}").index(1).build()))
                .build();

        AssistantMessageChunk merged = left.merge(right);

        assertEquals(2, merged.getToolCalls().size());
        assertEquals("a", merged.getToolCalls().get(0).getName());
        assertEquals("{", merged.getToolCalls().get(0).getArguments());
        assertEquals("b", merged.getToolCalls().get(1).getName());
        assertEquals("}", merged.getToolCalls().get(1).getArguments());
    }

    @Test
    void assistantChunkMergeStillMergesIndexlessStreamingDeltaIntoLastCall() {
        // Python parity: when neither fragment carries id or index, an incoming
        // fragment is a streaming delta of the most recent call.
        AssistantMessageChunk left = AssistantMessageChunk.builder()
                .role("assistant")
                .toolCalls(List.of(ToolCall.builder().type("function").name("a").arguments("{").build()))
                .build();
        AssistantMessageChunk right = AssistantMessageChunk.builder()
                .role("assistant")
                .toolCalls(List.of(ToolCall.builder().type("function").name("a").arguments("}").build()))
                .build();

        AssistantMessageChunk merged = left.merge(right);

        assertEquals(1, merged.getToolCalls().size());
        assertEquals("a", merged.getToolCalls().get(0).getName());
        assertEquals("{}", merged.getToolCalls().get(0).getArguments());
    }

    @Test
    void assistantChunkMergeHandlesContentToolCallsReasoningAndFinishReason() {
        AssistantMessageChunk left = AssistantMessageChunk.builder()
                .role("assistant")
                .content("Hello ")
                .toolCalls(List.of(ToolCall.builder().id("call_1").type("function").name("func").arguments("{").index(0).build()))
                .reasoningContent("Thinking step 1")
                .finishReason("null")
                .build();
        AssistantMessageChunk right = AssistantMessageChunk.builder()
                .role("assistant")
                .content("world!")
                .toolCalls(List.of(ToolCall.builder().id("call_1").type("function").name("").arguments("\"x\": 1}").build()))
                .reasoningContent("Thinking step 2")
                .finishReason("stop")
                .build();

        AssistantMessageChunk merged = left.merge(right);

        assertEquals("Hello world!", merged.getContentAsString());
        assertEquals(1, merged.getToolCalls().size());
        assertEquals("func", merged.getToolCalls().get(0).getName());
        assertEquals("{\"x\": 1}", merged.getToolCalls().get(0).getArguments());
        assertEquals("Thinking step 1Thinking step 2", merged.getReasoningContent());
        assertEquals("stop", merged.getFinishReason());
    }

    @Test
    void mergeKeepsFinishReasonWhenRightChunkCarriesJavaNull() {
        AssistantMessageChunk left = AssistantMessageChunk.builder()
                .role("assistant")
                .content("partial")
                .finishReason("tool_calls")
                .build();
        AssistantMessageChunk right = AssistantMessageChunk.builder()
                .role("assistant")
                .content("")
                .finishReason(null)
                .build();

        AssistantMessageChunk merged = left.merge(right);

        assertEquals("tool_calls", merged.getFinishReason());
    }

    @Test
    void assistantChunkMergeConcatenatesListsAndStreamingFields() {
        AssistantMessageChunk left = AssistantMessageChunk.builder()
                .role("assistant")
                .content(List.of(Map.of("type", "text", "text", "Hello")))
                .promptTokenIds(List.of(1, 2))
                .completionTokenIds(List.of(10))
                .logprobs(new LinkedHashMap<>(Map.of("content", List.of("a"))))
                .build();
        AssistantMessageChunk right = AssistantMessageChunk.builder()
                .role("assistant")
                .content(List.of(Map.of("type", "text", "text", "world")))
                .promptTokenIds(List.of(3, 4))
                .completionTokenIds(List.of(11, 12))
                .logprobs(new LinkedHashMap<>(Map.of("content", List.of("b"))))
                .build();

        AssistantMessageChunk merged = left.merge(right);

        assertEquals(2, merged.getContentAsList().size());
        assertEquals(List.of(1, 2), merged.getPromptTokenIds());
        assertEquals(List.of(10, 11, 12), merged.getCompletionTokenIds());
        assertEquals(Map.of("content", List.of("a", "b")), merged.getLogprobs());
    }

    @Test
    void toolChunkMergeConcatenatesContentAndPreservesToolCallId() {
        ToolMessageChunk merged = ToolMessageChunk.builder()
                .role("tool")
                .content("Partial ")
                .toolCallId("call_123")
                .build()
                .merge(ToolMessageChunk.builder()
                        .role("tool")
                        .content("result")
                        .toolCallId("")
                        .build());

        assertEquals("Partial result", merged.getContentAsString());
        assertEquals("call_123", merged.getToolCallId());
    }
}
