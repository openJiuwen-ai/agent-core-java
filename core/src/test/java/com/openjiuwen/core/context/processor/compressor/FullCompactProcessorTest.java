/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.compressor;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.context.ContextUtils;
import com.openjiuwen.core.context.context.SessionMemorySupport;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.schema.ContextEngineConfig;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Focused parity tests for full-compaction behavior.
 *
 * <p>Mirrors Python's tests for
 * {@code openjiuwen/core/context_engine/processor/compressor/full_compact_processor.py}.</p>
 *
 * <p>Mirrors Python's supplemental unit tests in
 * {@code tests/unit_tests/core/context_engine/test_full_compact_processor.py}.</p>
 */
class FullCompactProcessorTest {

    @TempDir
    Path tempDir;

    @Test
    void triggerAddMessagesRequiresCompletedRoundAndTokenThreshold() {
        FullCompactProcessorConfig config = config();
        config.setTriggerTotalTokens(10);
        FullCompactProcessor processor = new FullCompactProcessor(config, null);
        SessionModelContext context = new SessionModelContext(
                "ctx",
                "session",
                new ContextEngineConfig(),
                List.of(new UserMessage("trigger message ".repeat(10))),
                List.of(processor),
                messages -> messages.stream().mapToInt(message -> message.getContentAsString().length()).sum());

        boolean triggered = processor.triggerAddMessages(context,
                List.of(new AssistantMessage("new assistant payload")), Map.of()).toCompletableFuture().join();

        assertThat(triggered).isTrue();
    }

    @Test
    void addMessagesBuildsFullCompactReplacementAndCarriesSummaryAndUsage() {
        FullCompactProcessorConfig config = config();
        config.setTriggerTotalTokens(1);
        config.setCompressionCallMaxTokens(2000);
        config.setMessagesToKeep(0);
        config.setSessionMemoryEnabled(false);
        AssistantMessage response = new AssistantMessage("<analysis>hidden</analysis><summary>Generated compact</summary>");
        response.setUsageMetadata(UsageMetadata.builder().inputTokens(2).outputTokens(3).totalTokens(5).build());
        FullCompactProcessor processor = new FullCompactProcessor(config, modelReturning(response));
        SessionModelContext context = new SessionModelContext("ctx", "session", new ContextEngineConfig(),
                List.of(), List.of(processor), messages -> 100);

        context.addMessages(List.of(new UserMessage("Please compact"), new AssistantMessage("Done")))
                .toCompletableFuture().join();

        List<BaseMessage> messages = context.getMessages();
        assertThat(messages).hasSize(2);
        assertThat(messages.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(messages.get(0).getContentAsString()).startsWith(FullCompactProcessor.FULL_COMPACT_BOUNDARY_MARKER);
        assertThat(messages.get(1)).isInstanceOf(UserMessage.class);
        assertThat(messages.get(1).getContentAsString()).contains("Summary:\nGenerated compact");
        Map<String, Object> completed = context.compressionHistory().get(context.compressionHistory().size() - 1);
        assertThat(completed.get("compact_summary")).isEqualTo("Summary:\nGenerated compact");
        Map<?, ?> usage = (Map<?, ?>) completed.get("compression_usage");
        assertThat(((Number) usage.get("total_tokens")).longValue()).isEqualTo(5L);
    }

    @Test
    void sessionMemoryCandidateUsesCommittedNotesAndPreservesMessagesAfterAnchor() throws Exception {
        FullCompactProcessorConfig config = config();
        config.setTriggerTotalTokens(10000);
        FullCompactProcessor processor = new FullCompactProcessor(config, null);
        Path notes = tempDir.resolve("memory.md");
        Files.writeString(notes, "Persisted session memory");
        FakeSession session = new FakeSession("s1");
        SessionMemorySupport.updateSessionMemoryRuntime(session, Map.of(
                "memory_path", notes.toString(),
                "notes_upto_message_id", "msg-2",
                "is_extracting", true));
        SessionModelContext context = new SessionModelContext("ctx", "session", new ContextEngineConfig(),
                List.of(), List.of(processor), null);
        context.setSessionRef(session);
        List<BaseMessage> activeMessages = List.of(
                user("old-a", "msg-1"),
                assistant("old-b", "msg-2"),
                user("keep", "msg-3"));

        FullCompactProcessor.SessionMemoryReplacement result =
                processor.buildSessionMemoryMessages(context, List.of(), activeMessages, false);

        assertThat(result).isNotNull();
        assertThat(result.sessionMemoryMessage().getContentAsString()).contains("Persisted session memory");
        assertThat(result.messages().subList(2, result.messages().size())).containsExactly(activeMessages.get(2));
    }

    @Test
    void selectMessagesAfterSessionMemoryRejectsUnsafeAssistantToolAnchor() {
        FullCompactProcessor processor = new FullCompactProcessor(config(), null);
        AssistantMessage assistantWithTool = AssistantMessage.builder()
                .role("assistant")
                .content("")
                .toolCalls(List.of(ToolCall.builder()
                        .id("tc-1")
                        .name("read_file")
                        .type("function")
                        .arguments("{}")
                        .build()))
                .metadata(Map.of("context_message_id", "msg-2"))
                .build();
        List<BaseMessage> messages = List.of(
                user("u", "msg-1"),
                assistantWithTool,
                new ToolMessage("tool", "tc-1"),
                new AssistantMessage("answer"));

        List<BaseMessage> preserved = processor.selectMessagesAfterSessionMemory(messages,
                Map.of("notes_upto_message_id", "msg-2"), false);

        assertThat(preserved).isNull();
    }

    @Test
    void reinjectsSkillReadRoundOutsideKeptMessages() {
        FullCompactProcessorConfig config = config();
        config.setReinjectRecentSkills(1);
        FullCompactProcessor processor = new FullCompactProcessor(config, null);
        List<BaseMessage> source = List.of(
                new UserMessage("read skill"),
                AssistantMessage.builder()
                        .role("assistant")
                        .content("")
                        .toolCalls(List.of(ToolCall.builder()
                                .id("tc-skill")
                                .name("read_file")
                                .type("function")
                                .arguments("{\"file_path\":\"/skills/demo/SKILL.md\"}")
                                .build()))
                        .build(),
                new ToolMessage("{\"content\":\"# Demo\"}", "tc-skill"),
                new AssistantMessage("loaded"),
                new UserMessage("keep me"));

        List<BaseMessage> reinjected = processor.buildReinjectedStateMessages(null, source,
                List.of(source.get(4)), new UserMessage("summary"), new SystemMessage("boundary"), List.of("skills"));

        assertThat(reinjected).hasSize(1);
        assertThat(reinjected.get(0).getContentAsString())
                .startsWith(FullCompactProcessor.FULL_COMPACT_STATE_MARKER)
                .contains("[SKILLS]")
                .contains("{\"content\":\"# Demo\"}");
    }

    @Test
    void reinjectionPreservesPreviousSkillsWhenSourceRoundsCompacted() {
        FullCompactProcessorConfig config = config();
        config.setReinjectRecentSkills(2);
        FullCompactProcessor processor = new FullCompactProcessor(config, null);
        UserMessage previousSkills = new UserMessage(FullCompactProcessor.FULL_COMPACT_STATE_MARKER
                + "\n[SKILLS]\nrole=assistant, content={\"content\":\"# Old\"}");
        List<BaseMessage> source = List.of(
                previousSkills,
                new UserMessage("next question"),
                new AssistantMessage("answer"));

        List<BaseMessage> reinjected = processor.buildReinjectedStateMessages(null, source,
                List.of(), new UserMessage("summary"), new SystemMessage("boundary"), List.of("skills"));

        assertThat(reinjected).hasSize(1);
        assertThat(reinjected.get(0).getContentAsString()).contains("[SKILLS]").contains("# Old");
    }

    @Test
    void reinjectionMergesPreviousSkillsWithNewSkillReads() {
        FullCompactProcessorConfig config = config();
        config.setReinjectRecentSkills(3);
        FullCompactProcessor processor = new FullCompactProcessor(config, null);
        UserMessage previousSkills = new UserMessage(FullCompactProcessor.FULL_COMPACT_STATE_MARKER
                + "\n[SKILLS]\nrole=assistant, content={\"content\":\"# Old\"}");
        List<BaseMessage> source = List.of(
                previousSkills,
                new UserMessage("read new skill"),
                AssistantMessage.builder()
                        .role("assistant")
                        .content("")
                        .toolCalls(List.of(ToolCall.builder()
                                .id("tc-new-skill")
                                .name("read_file")
                                .type("function")
                                .arguments("{\"file_path\":\"/skills/new/SKILL.md\"}")
                                .build()))
                        .build(),
                new ToolMessage("{\"content\":\"# New\"}", "tc-new-skill"),
                new AssistantMessage("loaded"));

        List<BaseMessage> reinjected = processor.buildReinjectedStateMessages(null, source,
                List.of(), new UserMessage("summary"), new SystemMessage("boundary"), List.of("skills"));

        assertThat(reinjected).hasSize(2);
        assertThat(reinjected).anySatisfy(message ->
                assertThat(message.getContentAsString()).contains("[SKILLS]").contains("# Old"));
        assertThat(reinjected).anySatisfy(message ->
                assertThat(message.getContentAsString()).contains("[SKILLS]").contains("# New"));
    }

    @Test
    void reinjectionCapsAccumulatedSkillsWhenLimitIsZero() {
        FullCompactProcessorConfig config = config();
        config.setReinjectRecentSkills(0);
        FullCompactProcessor processor = new FullCompactProcessor(config, null);
        UserMessage olderSkills = new UserMessage(FullCompactProcessor.FULL_COMPACT_STATE_MARKER
                + "\n[SKILLS]\nrole=assistant, content={\"content\":\"# Old 1\"}");
        UserMessage newerSkills = new UserMessage(FullCompactProcessor.FULL_COMPACT_STATE_MARKER
                + "\n[SKILLS]\nrole=assistant, content={\"content\":\"# Old 2\"}");
        List<BaseMessage> source = List.of(
                olderSkills,
                newerSkills,
                new UserMessage("next question"),
                new AssistantMessage("answer"));

        List<BaseMessage> reinjected = processor.buildReinjectedStateMessages(null, source,
                List.of(), new UserMessage("summary"), new SystemMessage("boundary"), List.of("skills"));

        assertThat(reinjected).hasSize(1);
        assertThat(reinjected.get(0).getContentAsString()).contains("[SKILLS]").contains("# Old 2");
    }

    @Test
    void stripMediaContentHandlesLegacyStringFormMediaParts() throws Exception {
        Method method = FullCompactProcessor.class.getDeclaredMethod(
                "stripMediaContent", Object.class);
        method.setAccessible(true);
        List<Object> content = List.of(
                Map.of("type", "text", "text", "see this"),
                Map.of("type", "image_url", "image_url", "data:image/png;base64,AAAA"));

        Object stripped = method.invoke(null, content);

        assertThat(stripped.toString()).doesNotContain("base64").contains("[media omitted]");
    }

    @Test
    void stripMediaContentHandlesStringFormAudioHolder() throws Exception {
        Method method = FullCompactProcessor.class.getDeclaredMethod(
                "stripMediaContent", Object.class);
        method.setAccessible(true);
        List<Object> content = List.of(
                Map.of("type", "input_audio", "input_audio", "data:audio/wav;base64,AAAA"),
                Map.of("type", "audio", "audio", "data:audio/mpeg;base64,BBBB"));

        Object stripped = method.invoke(null, content);

        assertThat(stripped.toString()).doesNotContain("base64").contains("[media omitted]");
    }

    @Test
    void stripMediaContentPreservesAssistantToolCallForms() throws Exception {
        AssistantMessage assistant = new AssistantMessage();
        assistant.setContent(List.of(
                Map.of("type", "text", "text", "see image"),
                Map.of("type", "image_url", "image_url", "data:image/png;base64,AAAA")));
        assistant.setMetadata(new LinkedHashMap<>(Map.of("tool_call",
                Map.of("id", "tc-singular", "name", "bash", "arguments", "{}"))));
        assistant.setToolCalls(List.of(ToolCall.builder()
                .id("tc-plural").name("search").arguments("{}").build()));
        Method method = FullCompactProcessor.class.getDeclaredMethod(
                "stripMediaMessages", List.class);
        method.setAccessible(true);

        FullCompactProcessor processor = new FullCompactProcessor(config(), null);
        Object stripped = method.invoke(processor, List.of(assistant));

        @SuppressWarnings("unchecked")
        List<BaseMessage> strippedMessages = (List<BaseMessage>) stripped;
        BaseMessage copy = strippedMessages.get(0);
        assertThat(copy).isInstanceOf(AssistantMessage.class);
        assertThat(copy.getMetadata()).containsKey("tool_call");
        assertThat(ContextUtils.extractToolCallIds(copy)).contains("tc-singular", "tc-plural");
        assertThat(copy.getContentAsString()).doesNotContain("base64");
    }

    @Test
    void utilityExtractToolResultHintRespectsConfiguredTools() {
        assertThat(CompressorUtils.extractToolResultHint("grep", "{\"count\":3}", List.of("read_file"))).isEmpty();
        assertThat(CompressorUtils.extractToolResultHint("read_file",
                "{\"file_path\":\"/tmp/a.txt\",\"line_count\":7}", List.of("read_file")))
                .isEqualTo("result_path=/tmp/a.txt lines=7");
    }

    private static FullCompactProcessorConfig config() {
        FullCompactProcessorConfig config = new FullCompactProcessorConfig();
        config.setCompressionCallMaxTokens(2000);
        return config;
    }

    private static BaseMessage user(String content, String contextMessageId) {
        UserMessage message = new UserMessage(content);
        message.setMetadata(Map.of("context_message_id", contextMessageId));
        return message;
    }

    private static BaseMessage assistant(String content, String contextMessageId) {
        AssistantMessage message = new AssistantMessage(content);
        message.setMetadata(Map.of("context_message_id", contextMessageId));
        return message;
    }

    private static Model modelReturning(AssistantMessage message) {
        return new Model((messages, modelConfig, modelClientConfig, options) ->
                CompletableFuture.completedFuture(message));
    }

    private static final class FakeSession implements SessionMemorySupport.SessionStatePort {
        private final String sessionId;
        private final Map<String, Object> state = new LinkedHashMap<>();

        private FakeSession(String sessionId) {
            this.sessionId = sessionId;
        }

        @Override
        public Object getState(String key) {
            return state.get(key);
        }

        @Override
        public void updateState(Map<String, Object> update) {
            state.putAll(update);
        }

        @Override
        public String getSessionId() {
            return sessionId;
        }
    }
}
