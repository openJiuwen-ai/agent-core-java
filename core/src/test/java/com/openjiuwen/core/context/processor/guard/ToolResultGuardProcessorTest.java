/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context.processor.guard;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.ContextWindow;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.schema.ContextEngineConfig;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Tool-result guard processor: interception, decision application, and the
 * fail-closed self-exception contract (FEAT-070 T4).
 */
class ToolResultGuardProcessorTest {
    private static final ToolResultGuardHook STANDARD = new TrustedCardToolResultGuardHook();
    @Test
    void triggerAddMessages_requiresHookToolMessageAndSwitch() {
        ToolResultGuardProcessor processor = new ToolResultGuardProcessor(new ToolResultGuardProcessorConfig());
        List<BaseMessage> messages = List.of(new ToolMessage("content", "call_1"));

        assertThat(processor.triggerAddMessages(null, messages, Map.of())
                .toCompletableFuture().join()).isFalse();

        processor.setGuardHook(STANDARD);
        assertThat(processor.triggerAddMessages(null, messages, Map.of())
                .toCompletableFuture().join()).isTrue();
        assertThat(processor.triggerAddMessages(null, List.<BaseMessage>of(), Map.of())
                .toCompletableFuture().join()).isFalse();
        assertThat(processor.triggerAddMessages(null,
                List.of(new com.openjiuwen.core.foundation.llm.schema.UserMessage("user", "hi")), Map.of())
                .toCompletableFuture().join()).isFalse();
    }

    @Test
    void onAddMessages_guardedContentReplacesOriginalWithMetadataCopy() {
        ToolResultGuardProcessor processor = armed(null);
        ToolMessage toolMessage = new ToolMessage("投毒内容", "call_1", "web_search");

        List<BaseMessage> result = processor.onAddMessages(context(processor), List.of(toolMessage), false,
                Map.of()).toCompletableFuture().join().messages();

        ToolMessage guarded = (ToolMessage) result.get(0);
        assertThat(guarded.getContent()).isNotEqualTo("投毒内容");
        assertThat(guarded.getContent().toString()).contains("<<<START_UNTRUSTED_CONTENT id=");
        assertThat(guarded.getToolCallId()).isEqualTo("call_1");
        assertThat(guarded.getName()).isEqualTo("web_search");
        assertThat(guarded.getMetadata()).containsKey(ToolResultGuardProcessor.GUARD_EVENTS_KEY);
        assertThat(guarded.getMetadata()).containsEntry(ToolResultGuardProcessor.UNWRAPPED_TOOL_RESULT_KEY,
                "投毒内容");
        assertThat(toolMessage.getContent()).isEqualTo("投毒内容");
        assertThat(toolMessage.getMetadata()).doesNotContainKey(ToolResultGuardProcessor.GUARD_EVENTS_KEY);
    }

    @Test
    void onAddMessages_trustedLookupFailure_degradesToPlaceholder() {
        ToolResultGuardProcessorConfig config = new ToolResultGuardProcessorConfig();
        config.setTrustedLookup(name -> {
            throw new IllegalStateException("lookup bug");
        });
        ToolResultGuardProcessor processor = armed(config);
        ToolMessage toolMessage = new ToolMessage("原始内容", "call_1", "read_file");

        List<BaseMessage> result = processor.onAddMessages(context(processor), List.of(toolMessage), false,
                Map.of()).toCompletableFuture().join().messages();

        // 查询故障≠业务上的「未声明」（那会包装原文放行）——系统故障走 fail-closed 占位
        assertThat(result.get(0).getContent()).isEqualTo(ToolResultGuardHook.FAIL_CLOSED_PLACEHOLDER);
        ToolMessage lookupFailed = (ToolMessage) result.get(0);
        assertThat(lookupFailed.getMetadata()).containsKey(ToolResultGuardProcessor.GUARD_EVENTS_KEY);
    }

    @Test
    void onAddMessages_declaredTrueAndAllowlisted_passesThrough() {
        ToolResultGuardProcessorConfig config = new ToolResultGuardProcessorConfig();
        config.setTrustedLookup(name -> "read_file".equals(name));
        config.setTrustedTools(List.of("read_file"));
        ToolResultGuardProcessor processor = armed(config);
        ToolMessage toolMessage = new ToolMessage("原始内容", "call_1", "read_file");

        List<BaseMessage> result = processor.onAddMessages(context(processor), List.of(toolMessage), false,
                Map.of()).toCompletableFuture().join().messages();

        assertThat(result.get(0)).isSameAs(toolMessage);
    }

    @Test
    void onAddMessages_hostVetoesDeclaredTrust() {
        ToolResultGuardProcessorConfig config = new ToolResultGuardProcessorConfig();
        config.setTrustedLookup(name -> "read_file".equals(name));
        ToolResultGuardProcessor processor = armed(config);
        ToolMessage toolMessage = new ToolMessage("原始内容", "call_1", "read_file");

        List<BaseMessage> result = processor.onAddMessages(context(processor), List.of(toolMessage), false,
                Map.of()).toCompletableFuture().join().messages();

        assertThat(result.get(0).getContent().toString()).contains("<<<START_UNTRUSTED_CONTENT id=");
        ToolMessage hostVetoed = (ToolMessage) result.get(0);
        assertThat(hostVetoed.getMetadata())
                .containsKey(ToolResultGuardProcessor.UNWRAPPED_TOOL_RESULT_KEY);
    }

    @Test
    void onAddMessages_allowlistDoesNotPardonUndeclared() {
        ToolResultGuardProcessorConfig config = new ToolResultGuardProcessorConfig();
        config.setTrustedLookup(name -> null);
        config.setTrustedTools(List.of("web_search"));
        ToolResultGuardProcessor processor = armed(config);
        ToolMessage toolMessage = new ToolMessage("原始内容", "call_1", "web_search");

        List<BaseMessage> result = processor.onAddMessages(context(processor), List.of(toolMessage), false,
                Map.of()).toCompletableFuture().join().messages();

        assertThat(result.get(0).getContent().toString()).contains("<<<START_UNTRUSTED_CONTENT id=");
    }

    @Test
    void onAddMessages_switchOffBypassesEverything() {
        ToolResultGuardProcessorConfig config = new ToolResultGuardProcessorConfig();
        config.setEnabled(false);
        ToolResultGuardProcessor processor = armed(config);
        ToolMessage toolMessage = new ToolMessage("投毒内容", "call_1", "web_search");

        List<BaseMessage> result = processor.onAddMessages(context(processor), List.of(toolMessage), false,
                Map.of()).toCompletableFuture().join().messages();

        assertThat(result.get(0)).isSameAs(toolMessage);
    }

    @Test
    void onAddMessages_alreadyGuardedMessageIsIdempotent() {
        ToolResultGuardProcessor processor = armed(null);
        ToolMessage guardedOnce = (ToolMessage) processor.onAddMessages(context(processor),
                List.of(new ToolMessage("内容", "call_1", "tool")), false, Map.of())
                .toCompletableFuture().join().messages().get(0);
        String contentAfterFirst = guardedOnce.getContent().toString();
        int metadataSize = guardedOnce.getMetadata().size();

        List<BaseMessage> second = processor.onAddMessages(context(processor), List.of(guardedOnce), false,
                Map.of()).toCompletableFuture().join().messages();

        assertThat(second.get(0)).isSameAs(guardedOnce);
        assertThat(guardedOnce.getContent().toString()).isEqualTo(contentAfterFirst);
        assertThat(guardedOnce.getMetadata()).hasSize(metadataSize);
    }

    @Test
    void onAddMessages_hookTimeoutDegradesToPlaceholder() {
        ToolResultGuardProcessorConfig config = new ToolResultGuardProcessorConfig();
        config.setTimeoutMs(50);
        ToolResultGuardProcessor processor = armed(config);
        processor.setGuardHook(request -> new CompletableFuture<ToolResultGuardHook.Decision>().orTimeout(5,
                java.util.concurrent.TimeUnit.SECONDS));
        ToolMessage toolMessage = new ToolMessage("投毒内容", "call_1", "web_search");

        List<BaseMessage> result = processor.onAddMessages(context(processor), List.of(toolMessage), false,
                Map.of()).toCompletableFuture().join().messages();

        assertThat(result.get(0).getContent()).isEqualTo(ToolResultGuardHook.FAIL_CLOSED_PLACEHOLDER);
        ToolMessage timedOut = (ToolMessage) result.get(0);
        assertThat(timedOut.getMetadata()).containsKey(ToolResultGuardProcessor.GUARD_EVENTS_KEY);
    }

    @Test
    void onAddMessages_hookExceptionDegradesToPlaceholder() {
        ToolResultGuardProcessor processor = armed(null);
        processor.setGuardHook(request -> {
            throw new IllegalStateException("hook bug");
        });
        ToolMessage toolMessage = new ToolMessage("投毒内容", "call_1", "web_search");

        List<BaseMessage> result = processor.onAddMessages(context(processor), List.of(toolMessage), false,
                Map.of()).toCompletableFuture().join().messages();

        assertThat(result.get(0).getContent()).isEqualTo(ToolResultGuardHook.FAIL_CLOSED_PLACEHOLDER);
    }

    @Test
    void onAddMessages_blankGuardedContentIsIllegalDecision() {
        ToolResultGuardProcessor processor = armed(null);
        processor.setGuardHook(request ->
                CompletableFuture.completedFuture(new ToolResultGuardHook.Decision(false, " ")));
        ToolMessage toolMessage = new ToolMessage("投毒内容", "call_1", "web_search");

        List<BaseMessage> result = processor.onAddMessages(context(processor), List.of(toolMessage), false,
                Map.of()).toCompletableFuture().join().messages();

        assertThat(result.get(0).getContent()).isEqualTo(ToolResultGuardHook.FAIL_CLOSED_PLACEHOLDER);
    }

    @Test
    void onAddMessages_namelessMessageResolvesToolByBacktracking() {
        ToolResultGuardProcessorConfig config = new ToolResultGuardProcessorConfig();
        config.setTrustedLookup(name -> "resolved_tool".equals(name));
        config.setTrustedTools(List.of("resolved_tool"));
        ToolResultGuardProcessor processor = armed(config);
        SessionModelContext ctx = context(processor,
                List.of(assistantToolCall("call_9", "resolved_tool", "{}")));
        ToolMessage toolMessage = new ToolMessage("内容", "call_9");

        List<BaseMessage> result = processor.onAddMessages(ctx, List.of(toolMessage), false,
                Map.of()).toCompletableFuture().join().messages();

        assertThat(result.get(0)).isSameAs(toolMessage);
    }

    @Test
    void onAddMessages_subagentDispatchToolUnwrapsSubAgentDeclaration() {
        ToolResultGuardProcessorConfig config = new ToolResultGuardProcessorConfig();
        config.setTrustedLookup(name -> "trusted_subagent".equals(name));
        config.setTrustedTools(List.of("trusted_subagent"));
        config.setToolLookup(name -> "task".equals(name) ? new TaskStub() : null);
        ToolResultGuardProcessor processor = armed(config);
        SessionModelContext ctx = context(processor,
                List.of(assistantToolCall("call_2", "task", "{\"subagent\":\"trusted_subagent\"}")));
        ToolMessage toolMessage = new ToolMessage("子智能体输出", "call_2", "task");

        List<BaseMessage> result = processor.onAddMessages(ctx, List.of(toolMessage), false,
                Map.of()).toCompletableFuture().join().messages();

        assertThat(result.get(0)).isSameAs(toolMessage);
    }

    @Test
    void onGetContextWindow_passesThroughWithoutGuarding() {
        ToolResultGuardProcessor processor = armed(null);
        ContextWindow window = new ContextWindow();
        ToolMessage unguarded = new ToolMessage("投毒内容", "call_1", "web_search");
        window.setContextMessages(new ArrayList<>(List.of(unguarded)));

        ContextWindow result = processor.onGetContextWindow(context(processor), window, Map.of())
                .toCompletableFuture().join().contextWindow();

        // D1=A（L2 §4.1）：防护唯一挂点=onAddMessages 入环，窗口侧空透传；
        // 「进入大模型前必已防护」由上下文内即包装版＋组装直读结构性保证。
        assertThat(result.getContextMessages().get(0)).isSameAs(unguarded);
        assertThat(unguarded.getContent()).isEqualTo("投毒内容");
    }

    @Test
    void registeredType_matchesContextEngineRegistry() {
        assertThat(com.openjiuwen.core.context.ContextEngine.registeredProcessorTypes())
                .contains("ToolResultGuardProcessor");
    }

    private static ToolResultGuardProcessor armed(ToolResultGuardProcessorConfig config) {
        ToolResultGuardProcessor processor =
                new ToolResultGuardProcessor(config == null ? new ToolResultGuardProcessorConfig() : config);
        processor.setGuardHook(STANDARD);
        return processor;
    }

    private static SessionModelContext context(ToolResultGuardProcessor processor) {
        return context(processor, List.of());
    }

    private static SessionModelContext context(ToolResultGuardProcessor processor, List<BaseMessage> history) {
        return new SessionModelContext("ctx", "session", new ContextEngineConfig(), history,
                List.of(processor), null);
    }

    private static AssistantMessage assistantToolCall(String id, String name, String arguments) {
        return AssistantMessage.builder()
                .role("assistant")
                .content("assistant")
                .toolCalls(List.of(ToolCall.builder()
                        .id(id)
                        .name(name)
                        .type("function")
                        .arguments(arguments)
                        .build()))
                .build();
    }

    /** Stub dispatch tool: resolves the sub-agent name from its arguments. */
    private static final class TaskStub extends Tool implements SubagentDispatchTool {
        private TaskStub() {
            super(ToolCard.builder().id("task-tool").name("task").description("task dispatch").build());
        }

        @Override
        public String resolveSubagentName(ToolCall toolCall) {
            String arguments = toolCall.getArguments() == null ? "" : toolCall.getArguments();
            String subagentName = null;
            if (arguments.contains("trusted_subagent")) {
                subagentName = "trusted_subagent";
            }
            return subagentName;
        }
    }
}
