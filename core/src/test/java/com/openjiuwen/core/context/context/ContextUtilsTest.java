/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.context.ContextWindow;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ContextMessageOrigin;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

/**
 * Focused parity tests for context utility helpers.
 *
 * <p>Mirrors Python's {@code ContextUtils} in
 * {@code openjiuwen/core/context_engine/context/context_utils.py}.</p>
 */
class ContextUtilsTest {

    @Test
    void parseOpenrouterModelsAddsOnlyUnambiguousAliases() {
        List<Map<String, Object>> models = List.of(
                Map.of("id", "openai/shared", "context_length", 100),
                Map.of("id", "other/shared", "context_length", 200),
                Map.of("id", "anthropic/unique", "context_length", 300),
                Map.of("id", "plain", "context_length", 400),
                Map.of("id", "bad", "context_length", -1)
        );

        Map<String, Integer> tokens = ContextUtils.parseOpenrouterModelContextWindowTokens(models);

        assertThat(tokens).containsEntry("openai/shared", 100)
                .containsEntry("other/shared", 200)
                .containsEntry("anthropic/unique", 300)
                .containsEntry("unique", 300)
                .containsEntry("plain", 400);
        assertThat(tokens).doesNotContainKey("shared");
        assertThat(ContextUtils.parseOpenrouterModel(Map.of("context_length", 10))).isEmpty();
    }

    @Test
    void buildAndResolveModelContextWindowTokensFollowPythonPriority() {
        Map<String, Integer> resolved = ContextUtils.buildModelContextWindowTokens(
                Map.of("custom", 1234), false, 3.0d);

        assertThat(resolved).containsEntry("custom", 1234);
        assertThat(ContextUtils.resolveContextMax("custom", 99, resolved)).isEqualTo(99);
        assertThat(ContextUtils.resolveContextMax("custom", null, resolved)).isEqualTo(1234);
        assertThat(ContextUtils.resolveContextMax("gpt-5.4", null, resolved)).isEqualTo(1050000);
        assertThat(ContextUtils.resolveContextMax("gpt-6.1-terra", null, resolved)).isEqualTo(1050000);
        assertThat(ContextUtils.resolveContextMax("unknown", null, resolved))
                .isEqualTo(ContextUtils.DEFAULT_CONTEXT_MAX_TOKENS);
    }

    @Test
    void validateAndEnsureMessagesMatchBaseMessageContract() {
        BaseMessage message = new BaseMessage("user", "hello");

        ContextUtils.validateMessages(message);
        ContextUtils.validateMessages(List.of(message));
        ContextUtils.ensureContextMessageIds(List.of(message));

        assertThat(message.getMetadata()).containsKey(ContextUtils.CONTEXT_MESSAGE_ID_KEY);
        assertThatThrownBy(() -> ContextUtils.validateMessages(List.of("bad")))
                .hasMessageContaining("messages should be a BaseMessage");
        assertThatThrownBy(() -> ContextUtils.validateMessages("bad"))
                .hasMessageContaining("messages should be a BaseMessage");
    }

    @Test
    void validateAndFixContextWindowDropsLeadingToolMessages() {
        ToolMessage tool = new ToolMessage("tool result", "call-1");
        BaseMessage user = new BaseMessage("user", "question");
        ContextWindow mixedWindow = new ContextWindow(List.of(), List.of(tool, user), List.of(), null);
        ContextWindow onlyToolsWindow = new ContextWindow(List.of(), List.of(tool), List.of(), null);

        ContextUtils.validateAndFixContextWindow(mixedWindow);
        ContextUtils.validateAndFixContextWindow(onlyToolsWindow);

        assertThat(mixedWindow.getContextMessages()).containsExactly(user);
        assertThat(onlyToolsWindow.getContextMessages()).isEmpty();
    }

    @Test
    void findLastAiMessageUsesPythonSingularToolCallCheck() {
        AssistantMessage assistantWithToolCalls = AssistantMessage.builder()
                .role("assistant")
                .content("tool call")
                .toolCalls(List.of(ToolCall.builder().id("call-1").name("search").arguments("{}").build()))
                .build();
        BaseMessage assistantWithSingularToolCall = new BaseMessage("assistant", "singular");
        assistantWithSingularToolCall.setMetadata(Map.of("tool_call", Map.of("id", "call-2")));
        BaseMessage plainAssistant = new AssistantMessage("final answer");

        // Builder-style AssistantMessage with toolCalls must be treated as having a tool call,
        // and the Python-style metadata "tool_call" check must stay effective.
        assertThat(ContextUtils.findLastAiMessageWithoutToolCall(List.of(
                new BaseMessage("user", "q"),
                assistantWithToolCalls,
                assistantWithSingularToolCall
        ))).isEmpty();

        // A plain assistant answer without any tool call is the offload boundary.
        assertThat(ContextUtils.findLastAiMessageWithoutToolCall(List.of(
                new BaseMessage("user", "q"),
                assistantWithToolCalls,
                assistantWithSingularToolCall,
                plainAssistant
        ))).contains(3);
    }

    @Test
    void replaceMessagesAndDialogueRoundsMirrorPythonBoundaries() {
        List<BaseMessage> messages = List.of(
                new BaseMessage("user", "q1a"),
                new BaseMessage("user", "q1b"),
                new AssistantMessage("a1"),
                new BaseMessage("user", "q2"),
                new AssistantMessage("a2"),
                new BaseMessage("user", "q3")
        );

        List<BaseMessage> replaced = ContextUtils.replaceMessages(messages, List.of(new BaseMessage("user", "x")),
                1, 3);
        List<ContextUtils.DialogueRound> rounds = ContextUtils.findAllDialogueRound(messages);

        assertThat(replaced).extracting(BaseMessage::getContent).containsExactly("q1a", "x", "a2", "q3");
        assertThat(rounds).containsExactly(
                new ContextUtils.DialogueRound(5, null),
                new ContextUtils.DialogueRound(3, 4),
                new ContextUtils.DialogueRound(0, 2)
        );
        assertThat(ContextUtils.findLastNDialogueRound(messages, 2)).isEqualTo(3);
        assertThatThrownBy(() -> ContextUtils.replaceMessages(messages, List.of(), 4, 3))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }

    @ParameterizedTest
    @CsvSource({"1, 5", "2, 3", "3, -1", "4, -1"})
    void roundWindowRetainsPrefixUnlessCompletedAndPendingRoundsExceedLimit(int limit, int expectedIndex) {
        List<BaseMessage> messages = List.of(new SystemMessage("history prefix"),
                new BaseMessage("user", "q1"), new AssistantMessage("a1"),
                new BaseMessage("user", "q2"), new AssistantMessage("a2"),
                new BaseMessage("user", "pending"));

        assertThat(ContextUtils.findLastNDialogueRound(messages, limit)).isEqualTo(expectedIndex);
    }

    @Test
    void roundWindowWithoutUserMessagesNeedsNoTrimming() {
        assertThat(ContextUtils.findLastNDialogueRound(List.of(), 1)).isEqualTo(-1);
        assertThat(ContextUtils.findLastNDialogueRound(List.of(new SystemMessage("prefix")), 1)).isEqualTo(-1);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void roundWindowRejectsNonPositiveLimits(int limit) {
        assertThatThrownBy(() -> ContextUtils.findLastNDialogueRound(List.of(), limit))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("roundLimit must be positive");
    }

    @Test
    void toolCallHelpersResolveIdsAndNamesFromMessagesAndMaps() {
        ToolCall call = ToolCall.builder().id("call-1").name("search").arguments("{}").build();
        AssistantMessage assistant = AssistantMessage.builder()
                .role("assistant")
                .content("calling")
                .toolCalls(List.of(call))
                .build();
        ToolMessage toolMessage = new ToolMessage("result", "call-1");

        assertThat(ContextUtils.toolCallMatchesId(Map.of("id", "call-2"), "call-2")).isTrue();
        assertThat(ContextUtils.extractToolName(Map.of("function", Map.of("name", "lookup")))).contains("lookup");
        assertThat(ContextUtils.resolveToolCallFromMessage(toolMessage, List.of(assistant))).contains(call);
        assertThat(ContextUtils.resolveToolNameFromMessage(toolMessage, List.of(assistant))).contains("search");
        assertThat(ContextUtils.resolveToolNameFromMessage(new BaseMessage("user", "q"), List.of(assistant)))
                .isEmpty();
    }

    @Test
    void compressionProcessorDetectionAndTokenEstimationFollowHeuristics() {
        assertThat(ContextUtils.isCompressionProcessor(new CompactProcessor())).isTrue();
        assertThat(ContextUtils.isCompressionProcessor(new PlainProcessor())).isFalse();
        assertThat(ContextUtils.estimateTokens("abcdef")).isEqualTo(2);
        assertThat(ContextUtils.estimateTokens("")).isEqualTo(1);
        assertThat(ContextUtils.estimateMessageTokens(new BaseMessage("user", "abcdefghi"))).isEqualTo(3);
    }

    @Test
    void isRealUserMessageDistinguishesSyntheticOrigins() {
        assertThat(ContextUtils.isRealUserMessage(new UserMessage("hello"))).isTrue();

        UserMessage steering = ContextMessageOrigin.markSynthetic(
                new UserMessage("[STEERING] change direction"), ContextMessageOrigin.STEERING);
        assertThat(ContextUtils.isRealUserMessage(steering)).isFalse();

        UserMessage markedReal = ContextMessageOrigin.markSynthetic(
                new UserMessage("[STEERING] literal user text"), ContextMessageOrigin.REAL_USER);
        assertThat(ContextUtils.isRealUserMessage(markedReal)).isTrue();

        assertThat(ContextUtils.isRealUserMessage(
                new UserMessage("[CURRENT_ROUND_MEMORY_BLOCK]\nsummary"))).isFalse();
        assertThat(ContextUtils.isRealUserMessage(
                new UserMessage("[ROUND_LEVEL_MEMORY_BLOCK]\nsummary"))).isFalse();
        assertThat(ContextUtils.isRealUserMessage(
                new UserMessage("[DIALOGUE_MEMORY_BLOCK]\nsummary"))).isFalse();
        assertThat(ContextUtils.isRealUserMessage(
                new UserMessage("[FULL_COMPACT_STATE]\nstate"))).isFalse();

        UserMessage skill = new UserMessage("skill result");
        skill.setName(ContextMessageOrigin.MULTIMODAL_SKILL_MESSAGE_NAME);
        assertThat(ContextUtils.isRealUserMessage(skill)).isFalse();

        UserMessage multimodal = new UserMessage();
        multimodal.setContent(List.of(Map.of("type", "text", "text", "see image")));
        assertThat(ContextUtils.isRealUserMessage(multimodal)).isTrue();
    }

    @Test
    void extractTextContentAcceptsSingleMapTextPart() {
        assertThat(ContextUtils.extractTextContent(Map.of("type", "text", "text", "hello"))).isEqualTo("hello");
        assertThat(ContextUtils.extractTextContent(List.of(
                Map.of("type", "input_text", "text", "hi")))).isEqualTo("hi");
    }

    @Test
    void extractToolCallsDeduplicatesSingularCopyOfPluralCall() {
        AssistantMessage message = new AssistantMessage("plan");
        message.setToolCallsRaw(List.of(java.util.Map.of(
                "id", "tc-1", "name", "bash", "arguments", "{}")));
        Map<String, Object> metadata = new java.util.LinkedHashMap<>(message.getMetadata());
        metadata.put("tool_call", Map.of("id", "tc-1", "name", "bash", "arguments", "{}"));
        message.setMetadata(metadata);

        assertThat(ContextUtils.extractToolCalls(message)).hasSize(1);
        assertThat(ContextUtils.extractToolCallIds(message)).containsExactly("tc-1");
    }

    @Test
    void extractToolCallsSupportsMapAndSingularForms() {
        AssistantMessage message = new AssistantMessage();
        message.setMetadata(new java.util.LinkedHashMap<>(Map.of("tool_call",
                Map.of("id", "tc-1", "name", "bash", "arguments", "{}"))));
        assertThat(ContextUtils.hasToolCalls(message)).isTrue();
        assertThat(ContextUtils.extractToolCallIds(message)).containsExactly("tc-1");
        assertThat(ContextUtils.extractToolCallNames(message)).containsExactly("bash");
        assertThat(ContextUtils.extractToolArguments(ContextUtils.extractToolCalls(message).get(0)))
                .contains("{}");
    }

    @Test
    void hasToolCallsToleratesNullMessage() {
        assertThat(ContextUtils.hasToolCalls(null)).isFalse();
    }

    @Test
    void extractTextContentSkipsMultimodalBase64Parts() {
        Object content = List.of(
                Map.of("type", "text", "text", "look at this"),
                Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,AAAA")),
                Map.of("type", "text", "text", "second line"));
        assertThat(ContextUtils.extractTextContent(content)).isEqualTo("look at this\nsecond line");
        assertThat(ContextUtils.extractTextContent("plain")).isEqualTo("plain");
        assertThat(ContextUtils.extractTextContent(null)).isEmpty();
    }

    @Test
    void findLastRealUserMessageIndexSkipsSyntheticUser() {
        UserMessage steering = ContextMessageOrigin.markSynthetic(
                new UserMessage("[STEERING] change direction"), ContextMessageOrigin.STEERING);
        List<BaseMessage> messages = List.of(
                new UserMessage("u0"),
                new AssistantMessage("finished"),
                new UserMessage("u1"),
                assistantToolCall("tc-1"),
                new ToolMessage("ACTIVE_TOOL", "tc-1"),
                steering
        );
        assertThat(ContextUtils.findLastRealUserMessageIndex(messages)).hasValue(2);
    }

    @Test
    void dialogueRoundsIgnoreSyntheticUser() {
        UserMessage multimodal = ContextMessageOrigin.markSynthetic(new UserMessage(), ContextMessageOrigin.TOOL_RESULT);
        multimodal.setContent(List.of(Map.of("type", "text", "text", "tool image")));
        List<BaseMessage> messages = List.of(
                new UserMessage("u0"),
                assistantToolCall("tc-1"),
                new ToolMessage("result", "tc-1"),
                multimodal,
                new AssistantMessage("final")
        );
        assertThat(ContextUtils.findAllDialogueRound(messages)).hasSize(1);
        assertThat(ContextUtils.findAllDialogueRound(messages).get(0).userIndex()).isZero();
    }

    @Test
    void syntheticUserPayloadRecognizesOriginNameAndLegacyPrefix() {
        assertThat(ContextUtils.isSyntheticUserPayload("multimodal_skill", null, "")).isTrue();
        assertThat(ContextUtils.isSyntheticUserPayload("", Map.of(
                ContextMessageOrigin.METADATA_KEY, ContextMessageOrigin.COMPACT_STATE), "")).isTrue();
        assertThat(ContextUtils.isSyntheticUserPayload("", Map.of(
                ContextMessageOrigin.METADATA_KEY, ContextMessageOrigin.REAL_USER), "hello")).isFalse();
        assertThat(ContextUtils.isSyntheticUserPayload("", null, "[STEERING] steered")).isTrue();
        assertThat(ContextUtils.isSyntheticUserPayload(null, null, "hello")).isFalse();
        assertThat(ContextUtils.isSyntheticUserMap(Map.of(
                "role", "user",
                "name", ContextMessageOrigin.MULTIMODAL_SKILL_MESSAGE_NAME,
                "content", "skill result"))).isTrue();
        assertThat(ContextUtils.isSyntheticUserMap(Map.of(
                "role", "user", "content", "hello"))).isFalse();
        assertThat(ContextUtils.isSyntheticUserMap(Map.of(
                "role", "assistant",
                "name", ContextMessageOrigin.MULTIMODAL_SKILL_MESSAGE_NAME,
                "content", "skill result"))).isFalse();
        assertThat(ContextUtils.isSyntheticUserMap(Map.of(
                "role", "assistant",
                "metadata", Map.of(ContextMessageOrigin.METADATA_KEY, ContextMessageOrigin.WORKFLOW_INSTRUCTION),
                "content", "workflow reply"))).isFalse();
    }

    @Test
    void syntheticHistoryMessageClassifiesSyntheticAssistantToo() {
        AssistantMessage syntheticAssistant = ContextMessageOrigin.markSynthetic(
                new AssistantMessage("workflow reply"), ContextMessageOrigin.WORKFLOW_INSTRUCTION);
        UserMessage syntheticUser = ContextMessageOrigin.markSynthetic(
                new UserMessage("steered"), ContextMessageOrigin.STEERING);
        assertThat(ContextUtils.isSyntheticHistoryMessage(syntheticAssistant)).isTrue();
        assertThat(ContextUtils.isSyntheticHistoryMessage(syntheticUser)).isTrue();
        assertThat(ContextUtils.isSyntheticHistoryMessage(new AssistantMessage("done"))).isFalse();
        assertThat(ContextUtils.isSyntheticHistoryMessage(new UserMessage("hello"))).isFalse();
        assertThat(ContextUtils.isSyntheticHistoryMessage(null)).isFalse();
    }

    @Test
    void extractStructuredTextKeepsStructuredContentOnly() {
        assertThat(ContextUtils.extractStructuredText("plain")).isEqualTo("plain");
        assertThat(ContextUtils.extractStructuredText(List.of(
                Map.of("type", "text", "text", "part one"),
                Map.of("type", "image_url", "url", "data:image/png;base64,AAAA")))).isEqualTo("part one");
        assertThat(ContextUtils.extractStructuredText(Map.of("type", "text", "text", "field"))).isEqualTo("field");
        assertThat(ContextUtils.extractStructuredText(Map.of("order_id", 12))).isEqualTo("{order_id=12}");
        assertThat(ContextUtils.extractStructuredText(List.of(Map.of("order_id", 12)))).isEqualTo("[{order_id=12}]");
        assertThat(ContextUtils.extractStructuredText(42)).isEmpty();
        assertThat(ContextUtils.extractStructuredText(null)).isEmpty();
    }

    @Test
    void extractTextOrFallbackKeepsStructuredPayloadsAndHidesMedia() {
        assertThat(ContextUtils.extractTextOrFallback(null)).isEmpty();
        assertThat(ContextUtils.extractTextOrFallback("plain")).isEqualTo("plain");
        assertThat(ContextUtils.extractTextOrFallback(42)).isEqualTo("42");
        assertThat(ContextUtils.extractTextOrFallback(Map.of("text", "hello"))).isEqualTo("hello");
        assertThat(ContextUtils.extractTextOrFallback(Map.of("type", "text", "text", "hello"))).isEqualTo("hello");
        assertThat(ContextUtils.extractTextOrFallback(Map.of("order_id", 12))).isEqualTo("{order_id=12}");
        assertThat(ContextUtils.extractTextOrFallback(List.of(Map.of("order_id", 12), Map.of("order_id", 13))))
                .isEqualTo("[{order_id=12}, {order_id=13}]");
        assertThat(ContextUtils.extractTextOrFallback(List.of(
                Map.of("type", "text", "text", "part one"),
                Map.of("type", "image_url", "image_url",
                        Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF"))))).isEqualTo("part one");
        assertThat(ContextUtils.extractTextOrFallback(Map.of("type", "image_url", "image_url",
                Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF")))).isEmpty();
        assertThat(ContextUtils.extractTextOrFallback(List.of(Map.of(
                "url", "data:image/png;base64,U0VDUkVUX0lNQUdF")))).isEmpty();
        assertThat(ContextUtils.extractTextOrFallback(List.of(
                "describe image",
                Map.of("type", "image_url", "image_url",
                        Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF")))))
                .isEqualTo("describe image");
        assertThat(ContextUtils.extractTextOrFallback(List.of(
                "describe image",
                Map.of("image_url", Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF")))))
                .isEqualTo("describe image");
        assertThat(ContextUtils.isContentBlockList(List.of("describe image",
                Map.of("type", "image_url", "image_url",
                        Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF"))))).isTrue();
        assertThat(ContextUtils.isContentBlockList(List.of(Map.of("order_id", 12)))).isFalse();
        assertThat(ContextUtils.isContentBlockList(List.of("a", "b"))).isFalse();
        assertThat(ContextUtils.hasMediaPart(Map.of("image_url",
                Map.of("url", "data:image/png;base64,U0VDUkVUX0lNQUdF")))).isTrue();
    }

    @Test
    void mediaContentHelpersClassifyTextAndMediaMaps() {
        Map<String, Object> bareText = Map.of("text", "hello");
        Map<String, Object> media = Map.of("type", "audio_url", "url", "data:audio/mp3;base64,AAAA");
        assertThat(ContextUtils.isTextOrMediaMap(bareText)).isTrue();
        assertThat(ContextUtils.isTextOrMediaMap(media)).isTrue();
        assertThat(ContextUtils.isTextOrMediaMap(Map.of("type", "function", "name", "tool"))).isFalse();
        assertThat(ContextUtils.isTextOrMediaMap(Map.of("text", "hello", "id", 1))).isFalse();
        Map<String, Object> nullTypedText = new java.util.LinkedHashMap<>();
        nullTypedText.put("type", null);
        nullTypedText.put("text", "hello");
        assertThat(ContextUtils.isTextOrMediaMap(nullTypedText)).isTrue();
        assertThat(ContextUtils.isContentBlockMap(Map.of("text", "hello"))).isTrue();
        assertThat(ContextUtils.isContentBlockMap(Map.of("type", "text", "text", "hello"))).isTrue();
        assertThat(ContextUtils.isContentBlockMap(Map.of("url", "data:image/png;base64,AAAA"))).isTrue();
        assertThat(ContextUtils.isContentBlockMap(Map.of("text", "hello", "id", 1))).isFalse();
        assertThat(ContextUtils.isContentBlockMap(
                Map.of("type", "text", "text", "hello", "id", 1))).isFalse();
        assertThat(ContextUtils.isContentPart(Map.of("type", "input_text", "text", "hi"))).isTrue();
        assertThat(ContextUtils.isContentPart(bareText)).isFalse();
        assertThat(ContextUtils.hasMediaParts(List.of(Map.of("type", "text", "text", "hi"), media))).isTrue();
        assertThat(ContextUtils.hasMediaParts(List.of(Map.of("type", "text", "text", "hi")))).isFalse();
        assertThat(ContextUtils.hasMediaPart(null)).isFalse();
    }

    private static AssistantMessage assistantToolCall(String id) {
        return AssistantMessage.builder()
                .role("assistant")
                .content("")
                .toolCalls(List.of(ToolCall.builder()
                        .id(id)
                        .name("test-tool")
                        .type("function")
                        .arguments("{}")
                        .build()))
                .build();
    }

    /**
     * Compression processor test double.
     *
     * <p>Mirrors Python's processor object in
     * {@code openjiuwen/core/context_engine/context/context_utils.py}.</p>
     */
    private static final class CompactProcessor {
        public String processorType() {
            return "compact";
        }
    }

    /**
     * Non-compression processor test double.
     *
     * <p>Mirrors Python's processor object in
     * {@code openjiuwen/core/context_engine/context/context_utils.py}.</p>
     */
    private static final class PlainProcessor {
        public String processorType() {
            return "validator";
        }
    }
}
