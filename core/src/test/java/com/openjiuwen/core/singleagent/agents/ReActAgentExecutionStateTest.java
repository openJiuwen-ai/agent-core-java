/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.agents;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.tool.ExternalTool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.external.ExternalToolPendingState;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolExecutionState;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.deep_agent.DeepAgentSession;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReActAgentExecutionStateTest {
    private static final String SESSION_ID = "execution-state-session";
    private static final String EXECUTION_A = "task.A[primary]";
    private static final String EXECUTION_B = "task.B[other]";
    private static final String TOOL_NAME = "approvalTool";
    private static final String EXTERNAL_TOOL_NAME = "frontendTool";

    private final InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
    private final List<DeepAgent> deepAgents = new ArrayList<>();

    @BeforeEach
    void installCheckpointer() {
        CheckpointerFactory.setDefaultCheckpointer(checkpointer);
    }

    @AfterEach
    void releaseCheckpointer() {
        deepAgents.forEach(DeepAgent::shutdown);
        checkpointer.release(SESSION_ID);
        CheckpointerFactory.setDefaultCheckpointer(null);
    }

    @ParameterizedTest
    @EnumSource(PendingKind.class)
    void pendingState_isScopedToExecutionAcrossCheckpointRoundTrips(PendingKind kind) {
        ScriptedReActAgent agent = pendingAgent(kind);
        AgentSession first = newSession(EXECUTION_A);

        Map<String, Object> interrupted = resultOf(agent.invoke(input("start A", EXECUTION_A), first));
        first.commit();

        assertThat(interrupted).containsEntry("result_type", kind.resultType);
        assertThat(first.getState(InterruptConstants.INTERRUPTION_KEY)).isNull();
        assertThat(first.getState(ReActAgent.EXTERNAL_TOOL_PENDING_KEY)).isNull();
        assertPendingRestored(kind, newSession(EXECUTION_A));

        AgentSession second = newSession(EXECUTION_B);
        Map<String, Object> secondResult = resultOf(agent.invoke(input("start B", EXECUTION_B), second));
        second.commit();

        assertThat(secondResult).containsEntry("result_type", "answer").containsEntry("output", "B finished");
        assertThat(agent.executionCount).isEqualTo(kind == PendingKind.EXTERNAL ? 0 : 1);
        assertThat(lastUserMessages(agent)).contains("start B");
        assertPendingRestored(kind, newSession(EXECUTION_A));
        assertNoPendingRestored(newSession(EXECUTION_B));

        AgentSession resumed = newSession(EXECUTION_A);
        Map<String, Object> resumedResult = resultOf(agent.invoke(resumeInput(kind, EXECUTION_A), resumed));
        resumed.commit();

        assertThat(resumedResult).containsEntry("result_type", "answer").containsEntry("output", "A resumed");
        assertThat(agent.executionCount).isEqualTo(kind == PendingKind.EXTERNAL ? 0 : 2);
        assertNoPendingRestored(newSession(EXECUTION_A));
        assertNoPendingRestored(newSession(EXECUTION_B));

        AgentSession followUp = newSession(EXECUTION_B);
        Map<String, Object> followUpResult = resultOf(agent.invoke(input("B follow up", EXECUTION_B), followUp));
        followUp.commit();

        assertThat(followUpResult).containsEntry("output", "B follow up finished");
        assertThat(lastUserMessages(agent)).contains("start B", "B follow up");
        assertNoPendingRestored(newSession(EXECUTION_B));
    }

    @ParameterizedTest
    @EnumSource(value = PendingKind.class, names = {"PERMISSION", "EXTERNAL"})
    void scopedModelRequests_pairToolCallsWithoutRewritingSharedHistory(PendingKind kind) throws Exception {
        Queue<AssistantMessage> responses = new ArrayDeque<>(List.of(
                toolCallMessage(kind),
                new AssistantMessage("B finished"),
                new AssistantMessage("A resumed")
        ));
        List<List<BaseMessage>> requests = new ArrayList<>();
        Model model = mock(Model.class);
        when(model.invoke(anyList(), any(ModelInvokeOptions.class))).thenAnswer(invocation -> {
            List<BaseMessage> messages = invocation.getArgument(0);
            requests.add(List.copyOf(messages));
            return CompletableFuture.completedFuture(responses.remove());
        });
        ProtocolReActAgent agent = protocolAgent(kind, model);

        AgentSession first = newSession(EXECUTION_A);
        assertThat(resultOf(agent.invoke(input("start A", EXECUTION_A), first)))
                .containsEntry("result_type", kind.resultType);
        first.commit();

        AgentSession second = newSession(EXECUTION_B);
        assertThat(resultOf(agent.invoke(input("start B", EXECUTION_B), second)))
                .containsEntry("result_type", "answer")
                .containsEntry("output", "B finished");
        second.commit();

        AgentSession resumed = newSession(EXECUTION_A);
        assertThat(resultOf(agent.invoke(resumeInput(kind, EXECUTION_A), resumed)))
                .containsEntry("result_type", "answer")
                .containsEntry("output", "A resumed");
        resumed.commit();

        assertThat(requests).hasSize(3);
        assertToolProtocol(requests);
        assertThat(userContents(requests.get(1))).contains("start B");
        assertThat(toolMessages(requests.get(1))).singleElement().satisfies(message -> {
            assertThat(message.getToolCallId()).isEqualTo("call-A");
            assertThat(message.getContentAsString()).containsIgnoringCase("pending").contains("no result");
        });

        List<BaseMessage> resumedRequest = requests.get(2);
        assertThat(userContents(resumedRequest)).contains("start A", "start B");
        assertThat(assistantContents(resumedRequest)).contains("B finished");
        int originalAssistant = indexOfToolCall(resumedRequest, "call-A");
        int realToolResult = indexOfToolMessage(resumedRequest, "call-A");
        int secondUser = indexOfUserMessage(resumedRequest, "start B");
        assertThat(toolMessages(resumedRequest)).singleElement().satisfies(message ->
                assertThat(message.getContentAsString()).contains(expectedToolResult(kind)));
        assertThat(realToolResult).isEqualTo(originalAssistant + 1);
        assertThat(secondUser).isGreaterThan(realToolResult);

        AgentSession rawSession = newSession(EXECUTION_B);
        List<BaseMessage> persisted = agent.getContextEngine().createContext(null, rawSession)
                .getMessages(null, true);
        assertThat(userContents(persisted)).contains("start A", "start B");
        assertThat(assistantContents(persisted)).contains("B finished", "A resumed");
        assertThat(toolMessages(persisted)).singleElement().satisfies(message ->
                assertThat(message.getContentAsString()).contains(expectedToolResult(kind))
                        .doesNotContain("no result"));
    }

    @Test
    void scopedState_ordinaryStringResumeDoesNotLeakToAnotherExecution() {
        ScriptedReActAgent agent = pendingAgent(PendingKind.WORKFLOW);
        AgentSession first = newSession(EXECUTION_A);
        assertThat(resultOf(agent.invoke(input("start A", EXECUTION_A), first)))
                .containsEntry("result_type", "interrupt");
        first.commit();

        AgentSession resumed = newSession(EXECUTION_A);
        Map<String, Object> resumedResult = resultOf(agent.invoke(input("continue A", EXECUTION_A), resumed));
        resumed.commit();

        assertThat(resumedResult).containsEntry("result_type", "answer").containsEntry("output", "B finished");
        assertNoPendingRestored(newSession(EXECUTION_A));
        assertNoPendingRestored(newSession(EXECUTION_B));
    }

    @Test
    void noScope_keepsOriginalStateKeysAndExplicitResume() {
        ScriptedReActAgent agent = pendingAgent(PendingKind.WORKFLOW, true);
        AgentSession session = new AgentSession(SESSION_ID, null, agent.getCard());
        session.preRun(Map.of());

        assertThat(resultOf(agent.invoke(Map.of("query", "legacy start"), session)))
                .containsEntry("result_type", "interrupt");
        session.commit();
        assertThat(session.getState(InterruptConstants.INTERRUPTION_KEY)).isInstanceOf(InterruptionState.class);

        AgentSession legacyRestored = new AgentSession(SESSION_ID, null, agent.getCard());
        legacyRestored.preRun(Map.of());
        assertThat(resultOf(agent.invoke(Map.of("query", "legacy answer"), legacyRestored)))
                .containsEntry("result_type", "answer")
                .containsEntry("output", "A resumed");
        legacyRestored.commit();
        AgentSession legacyVerified = new AgentSession(SESSION_ID, null, agent.getCard());
        legacyVerified.preRun(Map.of());
        assertThat(legacyVerified.getState(InterruptConstants.INTERRUPTION_KEY)).isNull();

        AgentSession restored = new AgentSession(SESSION_ID, null, agent.getCard());
        restored.preRun(Map.of());
        InteractiveInput legacyInput = new InteractiveInput();
        legacyInput.update("approvalTool", "legacy answer");
        assertThat(resultOf(agent.invoke(Map.of("query", legacyInput), restored)))
                .containsEntry("result_type", "answer")
                .containsEntry("output", "A resumed");
        restored.commit();
        AgentSession verified = new AgentSession(SESSION_ID, null, agent.getCard());
        verified.preRun(Map.of());

        assertThat(verified.getState(InterruptConstants.INTERRUPTION_KEY)).isNull();
        assertThat(verified.getState(ReActAgent.EXTERNAL_TOOL_PENDING_KEY)).isNull();
    }

    @Test
    void scopeBinding_isClearableAndUnsupportedCustomSessionsRejectExplicitIdentity() {
        AgentSession session = new AgentSession("binding-session", null, null);
        AgentSessionApi custom = new MinimalSession();

        assertThat(session.withExecutionScope(EXECUTION_A)).isSameAs(session);
        assertThat(session.executionScope()).contains(EXECUTION_A);
        assertThat(session.withExecutionScope(null)).isSameAs(session);
        assertThat(session.executionScope()).isEmpty();
        assertThatThrownBy(() -> session.withExecutionScope(" \t"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Execution scope");
        assertThatThrownBy(() -> custom.withExecutionScope(EXECUTION_A))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("not supported");
        assertThat(custom.withExecutionScope(null)).isSameAs(custom);
    }

    @Test
    void directInvoke_executionInputIsolatesPendingStateAndResumesOriginalExecution() {
        ScriptedReActAgent agent = pendingAgent(PendingKind.WORKFLOW);
        AgentSession session = unboundSession(agent);
        AgentSession sessionB = unboundSession(agent);

        assertThat(resultOf(agent.invoke(input("start A", EXECUTION_A), session)))
                .containsEntry("result_type", "interrupt");
        session.commit();
        assertThat(session.executionScope()).contains(EXECUTION_A);

        assertThat(resultOf(agent.invoke(input("start B", EXECUTION_B), sessionB)))
                .containsEntry("result_type", "answer")
                .containsEntry("output", "B finished");
        sessionB.commit();
        assertThat(sessionB.executionScope()).contains(EXECUTION_B);

        AgentSession resumedSession = unboundSession(agent);
        assertThat(resultOf(agent.invoke(resumeInput(PendingKind.WORKFLOW, EXECUTION_A), resumedSession)))
                .containsEntry("result_type", "answer")
                .containsEntry("output", "A resumed");
        resumedSession.commit();
        assertNoPendingRestored(resumedSession);
    }

    @Test
    void directInvoke_plainStringResumesBoundExecutionThenReleasesScope() {
        ScriptedReActAgent agent = pendingAgent(PendingKind.WORKFLOW, true);
        AgentSession session = unboundSession(agent);
        assertThat(resultOf(agent.invoke(input("start A", EXECUTION_A), session)))
                .containsEntry("result_type", "interrupt");
        session.commit();
        assertPendingRestored(PendingKind.WORKFLOW, session);

        ScriptedReActAgent otherAgent = pendingAgent(PendingKind.WORKFLOW, true);
        AgentSession otherSession = unboundSession(otherAgent);
        assertThat(resultOf(otherAgent.invoke(input("start B", EXECUTION_B), otherSession)))
                .containsEntry("result_type", "interrupt");
        otherSession.commit();
        assertPendingRestored(PendingKind.WORKFLOW, otherSession);

        Map<String, Object> resumedResult = resultOf(agent.invoke("continue A", session));
        session.commit();

        assertThat(resumedResult).containsEntry("result_type", "answer").containsEntry("output", "A resumed");
        assertThat(session.executionScope()).isEmpty();
        assertNoPendingRestored(session);
        assertPendingRestored(PendingKind.WORKFLOW, otherSession);
    }

    @Test
    void directInvoke_plainStringWithoutPendingRestoresUnscopedBehavior() {
        ScriptedReActAgent agent = pendingAgent(PendingKind.WORKFLOW, true);
        AgentSession session = unboundSession(agent);
        assertThat(resultOf(agent.invoke(input("start A", EXECUTION_A), session)))
                .containsEntry("result_type", "interrupt");
        session.commit();
        assertThat(resultOf(agent.invoke("continue A", session)))
                .containsEntry("result_type", "answer")
                .containsEntry("output", "A resumed");
        session.commit();
        assertThat(session.executionScope()).isEmpty();

        ScriptedReActAgent otherAgent = pendingAgent(PendingKind.WORKFLOW, true);
        AgentSession otherSession = unboundSession(otherAgent);
        assertThat(resultOf(otherAgent.invoke(input("start B", EXECUTION_B), otherSession)))
                .containsEntry("result_type", "interrupt");
        otherSession.commit();

        assertThat(resultOf(agent.invoke("new unscoped input", session)))
                .containsEntry("result_type", "answer");
        session.commit();

        assertThat(session.executionScope()).isEmpty();
        assertNoPendingRestored(newSession(EXECUTION_A));
        assertPendingRestored(PendingKind.WORKFLOW, otherSession);
    }

    @Test
    void directInvoke_withoutExecutionClearsOldBindingAndPreservesUnscopedResume() {
        ScriptedReActAgent agent = pendingAgent(PendingKind.WORKFLOW, true);
        AgentSession session = unboundSession(agent);

        assertThat(resultOf(agent.invoke(input("start A", EXECUTION_A), session)))
                .containsEntry("result_type", "interrupt");
        session.commit();
        assertThat(session.executionScope()).contains(EXECUTION_A);
        assertPendingRestored(PendingKind.WORKFLOW, session);

        ScriptedReActAgent legacyAgent = pendingAgent(PendingKind.WORKFLOW, true);
        AgentSession legacySession = unboundSession(agent);
        assertThat(resultOf(legacyAgent.invoke(Map.of("query", "legacy start"), legacySession)))
                .containsEntry("result_type", "interrupt");
        legacySession.commit();
        assertThat(legacySession.executionScope()).isEmpty();
        assertThat(legacySession.getState(InterruptConstants.INTERRUPTION_KEY)).isInstanceOf(InterruptionState.class);

        assertThat(resultOf(agent.invoke(Map.of("query", resumeInput(PendingKind.WORKFLOW).get("query")), session)))
                .containsEntry("result_type", "answer")
                .containsEntry("output", "A resumed");
        session.commit();
        assertThat(session.executionScope()).isEmpty();
        assertNoPendingRestored(unboundSession(agent));
    }

    @Test
    void directInvoke_customSessionRejectsIdentityAndKeepsNoIdentityBehavior() {
        ScriptedReActAgent agent = pendingAgent(PendingKind.WORKFLOW);
        AgentSessionApi custom = new MinimalSession();

        assertThatThrownBy(() -> agent.invoke(input("start A", EXECUTION_A), custom))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("not supported");

        ScriptedReActAgent ordinaryAgent = respondingAgent("ordinary answer");
        assertThat(resultOf(ordinaryAgent.invoke(Map.of("query", "ordinary input"), custom)))
                .containsEntry("result_type", "answer")
                .containsEntry("output", "ordinary answer");
    }

    @Test
    void directInvoke_rejectsInvalidExecutionIdentity() {
        ScriptedReActAgent agent = pendingAgent(PendingKind.WORKFLOW);
        AgentSession session = unboundSession(agent);
        Map<String, Object> invalidType = new HashMap<>();
        invalidType.put("query", "invalid");
        invalidType.put("execution_id", 1);
        Map<String, Object> invalidNull = new HashMap<>();
        invalidNull.put("query", "invalid");
        invalidNull.put("execution_id", null);

        assertThatThrownBy(() -> agent.invoke(invalidType, session))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("execution_id");
        assertThatThrownBy(() -> agent.invoke(Map.of("query", "invalid", "execution_id", " "), session))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-blank string");
        assertThatThrownBy(() -> agent.invoke(invalidNull, session))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-blank string");
    }

    @Test
    void otherExecutionResults_startNewInputWithoutConsumingPendingState() {
        ScriptedReActAgent agent = pendingAgent(PendingKind.EXTERNAL);
        AgentSession first = newSession(EXECUTION_A);
        agent.invoke(input("start A", EXECUTION_A), first);
        first.commit();

        AgentSession second = newSession(EXECUTION_B);
        Map<String, Object> result = resultOf(agent.invoke(Map.of(
                "query", "start B",
                "execution_id", EXECUTION_B,
                "external_tool_results", List.of(Map.of("tool_call_id", "call-A", "result", "B answer"))
        ), second));
        second.commit();

        assertThat(result).containsEntry("result_type", "answer").containsEntry("output", "B finished");
        assertPendingRestored(PendingKind.EXTERNAL, newSession(EXECUTION_A));
        assertNoPendingRestored(newSession(EXECUTION_B));
    }

    @Test
    void deepAgent_bindsAndClearsExecutionScopeForRequest() {
        ScopeObserver observer = new ScopeObserver();
        DeepAgent agent = deepAgent(observer, false);
        AgentSession caller = new AgentSession(SESSION_ID, null, agent.getCard());

        agent.invoke(Map.of("query", "A input", "execution_id", EXECUTION_A), caller);
        assertThat(observer.scopes).containsExactly(EXECUTION_A);
        assertThat(caller.executionScope()).contains(EXECUTION_A);

        agent.invoke(Map.of("query", "next input"), caller);
        assertThat(observer.scopes).containsExactly(EXECUTION_A, null);
        assertThat(caller.executionScope()).isEmpty();
    }

    @Test
    void deepAgent_propagatesExecutionScopeToInnerStreamingSession() {
        StreamingScopeAgent inner = new StreamingScopeAgent();
        DeepAgent agent = deepAgent(inner);
        AgentSession caller = new AgentSession(SESSION_ID, null, agent.getCard());
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("query", "stream A");
        inputs.put("execution_id", EXECUTION_A);
        inputs.put("conversation_id", SESSION_ID);

        List<Object> chunks = drain(agent.stream(inputs, caller, List.of(StreamMode.OUTPUT)));

        assertThat(inner.scopes).containsExactly(EXECUTION_A);
        assertThat(inner.sessionIds).containsExactly(SESSION_ID);
        assertThat(chunks).isNotEmpty();
        assertThat(caller.executionScope()).contains(EXECUTION_A);
        InteractiveInput resume = new InteractiveInput();
        resume.update("confirm", "continue");
        Map<String, Object> result = agent.invoke(Map.of(
                "query", resume, "execution_id", EXECUTION_A, "conversation_id", SESSION_ID), caller);
        assertThat(result).containsEntry("output", "resumed");
        assertThat(inner.scopes).containsExactly(EXECUTION_A, EXECUTION_A);
    }

    @Test
    void deepAgentStream_executionScopesIsolatePendingStateAndResume() {
        ScriptedReActAgent inner = pendingAgent(PendingKind.PERMISSION);
        DeepAgent agent = deepAgent(inner);
        AgentSession first = new AgentSession(SESSION_ID, null, agent.getCard());

        List<Object> interrupted = drain(agent.stream(deepAgentInput("start A", EXECUTION_A),
                first, List.of(StreamMode.OUTPUT)));

        assertThat(interrupted).anyMatch(chunk -> chunk instanceof OutputSchema schema
                && InterruptConstants.INTERACTION.equals(schema.getType()));
        assertPendingRestored(PendingKind.PERMISSION, newSession(EXECUTION_A, agent.getCard()));

        AgentSession second = new AgentSession(SESSION_ID, null, agent.getCard());
        // 正常路径内层已转发 answer 帧，外层不再追加整包：终答取转发的那一帧
        Map<String, Object> secondResult = terminalAnswer(drain(agent.stream(
                deepAgentInput("start B", EXECUTION_B), second, List.of(StreamMode.OUTPUT))));

        assertThat(secondResult).containsEntry("result_type", "answer").containsEntry("output", "B finished");
        assertThat(inner.modelMessages).hasSize(2);
        assertThat(lastUserMessages(inner)).contains("start B");
        assertThat(inner.executionCount).isEqualTo(1);
        assertPendingRestored(PendingKind.PERMISSION, newSession(EXECUTION_A, agent.getCard()));
        assertNoPendingRestored(newSession(EXECUTION_B, agent.getCard()));

        AgentSession resumed = new AgentSession(SESSION_ID, null, agent.getCard());
        Map<String, Object> resume = deepAgentInput(resumeInput(PendingKind.PERMISSION).get("query"), EXECUTION_A);
        Map<String, Object> resumedResult = topLevelResult(drain(agent.stream(resume, resumed,
                List.of(StreamMode.OUTPUT))));

        assertThat(resumedResult).containsEntry("result_type", "answer").containsEntry("output", "A resumed");
        assertThat(inner.executionCount).isEqualTo(2);
        assertNoPendingRestored(newSession(EXECUTION_A, agent.getCard()));
        assertNoPendingRestored(newSession(EXECUTION_B, agent.getCard()));
    }

    @Test
    void deepAgent_rejectsInvalidExecutionIdentity() {
        DeepAgent agent = deepAgent(new ScopeObserver(), false);
        DeepAgentSession session = new DeepAgentSession(SESSION_ID);
        Map<String, Object> invalidType = new HashMap<>();
        invalidType.put("query", "invalid");
        invalidType.put("execution_id", 1);
        Map<String, Object> invalidNull = new HashMap<>();
        invalidNull.put("query", "invalid");
        invalidNull.put("execution_id", null);

        assertThatThrownBy(() -> agent.invoke(invalidType, session))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("execution_id");
        assertThatThrownBy(() -> agent.invoke(Map.of("query", "invalid", "execution_id", " "), session))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-blank string");
        assertThatThrownBy(() -> agent.invoke(invalidNull, session))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-blank string");
    }

    private static Map<String, Object> deepAgentInput(Object query, String executionId) {
        return Map.of("query", query, "execution_id", executionId, "conversation_id", SESSION_ID);
    }

    private AgentSession unboundSession(ScriptedReActAgent agent) {
        AgentSession session = new AgentSession(SESSION_ID, null, agent.getCard());
        session.preRun(Map.of());
        return session;
    }

    private static Map<String, Object> input(String query, String executionId) {
        return Map.of("query", query, "execution_id", executionId);
    }

    private AgentSession newSession(String executionId) {
        AgentSession session = new AgentSession(SESSION_ID, null, null);
        session.withExecutionScope(executionId);
        session.preRun(Map.of());
        return session;
    }

    private AgentSession newSession(String executionId, AgentCard card) {
        AgentSession session = new AgentSession(SESSION_ID, null, card);
        session.withExecutionScope(executionId);
        session.preRun(Map.of());
        return session;
    }

    private void assertPendingRestored(PendingKind kind, AgentSession session) {
        Optional<Object> state = ToolExecutionState.load(session, InterruptConstants.INTERRUPTION_KEY);
        Optional<Object> external = ToolExecutionState.load(session, ReActAgent.EXTERNAL_TOOL_PENDING_KEY);
        if (kind == PendingKind.EXTERNAL) {
            assertThat(external).get().isInstanceOf(ExternalToolPendingState.class);
        } else if (kind == PendingKind.PERMISSION) {
            assertThat(state).get().isInstanceOf(ToolInterruptionState.class);
        } else {
            assertThat(state).get().isInstanceOf(InterruptionState.class);
        }
    }

    private void assertNoPendingRestored(AgentSession session) {
        assertThat(ToolExecutionState.load(session, InterruptConstants.INTERRUPTION_KEY)).isEmpty();
        assertThat(ToolExecutionState.load(session, ReActAgent.EXTERNAL_TOOL_PENDING_KEY)).isEmpty();
    }

    private static Map<String, Object> resumeInput(PendingKind kind, String executionId) {
        Map<String, Object> input = new HashMap<>(resumeInput(kind));
        input.put("execution_id", executionId);
        return input;
    }

    private static Map<String, Object> resumeInput(PendingKind kind) {
        if (kind == PendingKind.EXTERNAL) {
            return Map.of("external_tool_results", List.of(Map.of(
                    "tool_call_id", "call-A", "result", "A external result")));
        }
        InteractiveInput input = new InteractiveInput();
        input.update("call-A", "A approval");
        return Map.of("query", input);
    }

    private static ScriptedReActAgent respondingAgent(String response) {
        ScriptedReActAgent agent = new ScriptedReActAgent(PendingKind.WORKFLOW,
                new ArrayDeque<>(List.of(new AssistantMessage(response))));
        ReActAgentConfig config = new ReActAgentConfig();
        config.setPromptTemplate(List.of(Map.of("role", "system", "content", "System")));
        agent.configure(config);
        return agent;
    }

    private static ScriptedReActAgent pendingAgent(PendingKind kind) {
        return pendingAgent(kind, false);
    }

    private static ScriptedReActAgent pendingAgent(PendingKind kind, boolean resumeOnly) {
        Queue<AssistantMessage> responses = resumeOnly
                ? new ArrayDeque<>(List.of(toolCallMessage(kind),
                        new AssistantMessage("A resumed"), new AssistantMessage("A resumed")))
                : new ArrayDeque<>(List.of(
                        toolCallMessage(kind),
                        new AssistantMessage("B finished"),
                        new AssistantMessage("A resumed"),
                        new AssistantMessage("B follow up finished")
                ));
        ScriptedReActAgent agent = new ScriptedReActAgent(kind, responses);
        ReActAgentConfig config = new ReActAgentConfig();
        config.setPromptTemplate(List.of(Map.of("role", "system", "content", "System")));
        config.setMaxIterations(4);
        agent.configure(config);
        if (kind == PendingKind.EXTERNAL) {
            agent.getAbilityManager().add(new ExternalTool(toolCard("external-tool", EXTERNAL_TOOL_NAME)));
        } else {
            agent.getAbilityManager().add(toolCard("local-tool", TOOL_NAME));
        }
        return agent;
    }

    private static ProtocolReActAgent protocolAgent(PendingKind kind, Model model) {
        ProtocolReActAgent agent = new ProtocolReActAgent(kind);
        ReActAgentConfig config = new ReActAgentConfig();
        config.setPromptTemplate(List.of(Map.of("role", "system", "content", "System")));
        config.setMaxIterations(4);
        agent.configure(config);
        agent.setLlm(model);
        if (kind == PendingKind.EXTERNAL) {
            agent.getAbilityManager().add(new ExternalTool(toolCard("protocol-external-tool", EXTERNAL_TOOL_NAME)));
        } else {
            agent.getAbilityManager().add(toolCard("protocol-local-tool", TOOL_NAME));
        }
        return agent;
    }

    private static String expectedToolResult(PendingKind kind) {
        return kind == PendingKind.PERMISSION ? "A permission result" : "A external result";
    }

    private static void assertToolProtocol(List<List<BaseMessage>> requests) {
        for (int requestIndex = 0; requestIndex < requests.size(); requestIndex++) {
            assertToolProtocol(requests.get(requestIndex), requestIndex);
        }
    }

    private static void assertToolProtocol(List<BaseMessage> messages, int requestIndex) {
        Set<String> pendingToolCallIds = new HashSet<>();
        for (BaseMessage message : messages) {
            if (message instanceof ToolMessage toolMessage) {
                assertThat(pendingToolCallIds.remove(toolMessage.getToolCallId()))
                        .as("request %d contains an orphan ToolMessage for %s",
                                requestIndex, toolMessage.getToolCallId())
                        .isTrue();
                continue;
            }
            assertThat(pendingToolCallIds)
                    .as("request %d has unanswered tool calls before %s", requestIndex, message.getRole())
                    .isEmpty();
            if (message instanceof AssistantMessage assistantMessage && assistantMessage.getToolCalls() != null) {
                for (ToolCall toolCall : assistantMessage.getToolCalls()) {
                    assertThat(toolCall.getId()).isNotBlank();
                    assertThat(pendingToolCallIds.add(toolCall.getId())).isTrue();
                }
            }
        }
        assertThat(pendingToolCallIds)
                .as("request %d ends with unanswered tool calls", requestIndex)
                .isEmpty();
    }

    private static List<String> userContents(List<BaseMessage> messages) {
        return messages.stream()
                .filter(UserMessage.class::isInstance)
                .map(BaseMessage::getContentAsString)
                .toList();
    }

    private static List<String> assistantContents(List<BaseMessage> messages) {
        return messages.stream()
                .filter(AssistantMessage.class::isInstance)
                .map(BaseMessage::getContentAsString)
                .toList();
    }

    private static List<ToolMessage> toolMessages(List<BaseMessage> messages) {
        return messages.stream()
                .filter(ToolMessage.class::isInstance)
                .map(ToolMessage.class::cast)
                .toList();
    }

    private static int indexOfToolCall(List<BaseMessage> messages, String toolCallId) {
        for (int index = 0; index < messages.size(); index++) {
            if (messages.get(index) instanceof AssistantMessage assistantMessage
                    && assistantMessage.getToolCalls() != null
                    && assistantMessage.getToolCalls().stream().anyMatch(call -> toolCallId.equals(call.getId()))) {
                return index;
            }
        }
        throw new AssertionError("Assistant tool call not found: " + toolCallId);
    }

    private static int indexOfToolMessage(List<BaseMessage> messages, String toolCallId) {
        for (int index = 0; index < messages.size(); index++) {
            if (messages.get(index) instanceof ToolMessage toolMessage
                    && toolCallId.equals(toolMessage.getToolCallId())) {
                return index;
            }
        }
        throw new AssertionError("ToolMessage not found: " + toolCallId);
    }

    private static int indexOfUserMessage(List<BaseMessage> messages, String content) {
        for (int index = 0; index < messages.size(); index++) {
            if (messages.get(index) instanceof UserMessage && content.equals(messages.get(index).getContentAsString())) {
                return index;
            }
        }
        throw new AssertionError("UserMessage not found: " + content);
    }


    private static AssistantMessage toolCallMessage(PendingKind kind) {
        ToolCall call = toolCall(kind == PendingKind.EXTERNAL ? EXTERNAL_TOOL_NAME : TOOL_NAME);
        return AssistantMessage.builder().content("").toolCalls(List.of(call)).build();
    }

    private static ToolCard toolCard(String id, String name) {
        return ToolCard.builder()
                .id(id)
                .name(name)
                .description("Execution state test tool")
                .inputParams(Map.of("type", "object"))
                .build();
    }

    private static ToolCall toolCall(String name) {
        return ToolCall.builder().id("call-A").name(name).arguments("{}").build();
    }

    private static List<String> lastUserMessages(ScriptedReActAgent agent) {
        List<BaseMessage> messages = agent.modelMessages.get(agent.modelMessages.size() - 1);
        return messages.stream()
                .filter(UserMessage.class::isInstance)
                .map(BaseMessage::getContentAsString)
                .toList();
    }

    private DeepAgent deepAgent(ScopeObserver observer, boolean enableTaskLoop) {
        AgentCard card = new AgentCard("execution-state-deep-agent-" + UUID.randomUUID(),
                "execution-state-deep-agent", "execution state test");
        DeepAgent agent = new DeepAgent(card,
                DeepAgentConfig.builder().enableTaskLoop(enableTaskLoop).build(), null);
        agent.setReactAgent(observer, true);
        deepAgents.add(agent);
        return agent;
    }

    private DeepAgent deepAgent(ReActAgent inner) {
        AgentCard card = new AgentCard("execution-state-deep-stream-" + UUID.randomUUID(),
                "execution-state-deep-stream", "execution state test");
        DeepAgent agent = new DeepAgent(card,
                DeepAgentConfig.builder().enableTaskLoop(true).build(), null);
        agent.setReactAgent(inner, true);
        deepAgents.add(agent);
        return agent;
    }

    // 正常路径下外层不再追加整包：取内层转发的终答帧载荷
    private static Map<String, Object> terminalAnswer(List<Object> chunks) {
        for (int index = chunks.size() - 1; index >= 0; index--) {
            Object chunk = chunks.get(index);
            if (chunk instanceof OutputSchema schema && "answer".equals(schema.getType())
                    && schema.getPayload() instanceof Map<?, ?> payload) {
                Object output = payload.get("output");
                return resultOf(output instanceof Map<?, ?> outputMap ? outputMap : payload);
            }
        }
        throw new AssertionError("No forwarded terminal answer frame: " + chunks);
    }

    private static Map<String, Object> topLevelResult(List<Object> chunks) {
        for (Object chunk : chunks) {
            if (chunk instanceof OutputSchema schema && schema.getPayload() instanceof Map<?, ?> payload
                    && payload.get("output") instanceof Map<?, ?> output
                    && "deep_agent_result".equals(output.get("type"))) {
                return resultOf(output);
            }
        }
        throw new AssertionError("No top-level DeepAgent result: " + chunks);
    }

    private static List<Object> drain(Iterator<Object> iterator) {
        List<Object> chunks = new ArrayList<>();
        iterator.forEachRemaining(chunks::add);
        return chunks;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resultOf(Object result) {
        assertThat(result).isInstanceOf(Map.class);
        return (Map<String, Object>) result;
    }

    private enum PendingKind {
        PERMISSION("interrupt"),
        WORKFLOW("interrupt"),
        EXTERNAL("external_tool_call_required");

        private final String resultType;

        PendingKind(String resultType) {
            this.resultType = resultType;
        }
    }

    private static final class ProtocolReActAgent extends ReActAgent {
        private final PendingKind kind;
        private int executionCount;

        private ProtocolReActAgent(PendingKind kind) {
            super(new AgentCard("protocol-agent-" + UUID.randomUUID(),
                    "protocol-agent", "model protocol test"));
            this.kind = kind;
        }

        @Override
        public List<AbilityManager.ExecutionResult> executeToolCall(AgentCallbackContext ctx,
                                                                    List<ToolCall> toolCalls,
                                                                    AgentSessionApi session,
                                                                    ModelContext context) {
            executionCount++;
            ToolCall call = toolCalls.get(0);
            if (kind != PendingKind.PERMISSION || executionCount > 1) {
                ToolMessage message = new ToolMessage("A permission result", call.getId(), call.getName());
                context.addMessages(message).toCompletableFuture().join();
                return List.of(new AbilityManager.ExecutionResult("A permission result", message));
            }
            InterruptRequest request = new InterruptRequest("Approve tool", Map.of(), "");
            ToolInterruptException exception = new ToolInterruptException(request, call);
            return List.of(new AbilityManager.ExecutionResult(exception, null));
        }
    }

    private static final class ScriptedReActAgent extends ReActAgent {
        private final PendingKind kind;
        private final Queue<AssistantMessage> responses;
        private final List<List<BaseMessage>> modelMessages = new ArrayList<>();
        private int executionCount;

        private ScriptedReActAgent(PendingKind kind, Queue<AssistantMessage> responses) {
            super(new AgentCard("execution-state-agent-" + UUID.randomUUID(),
                    "execution-state-agent", "execution state test"));
            this.kind = kind;
            this.responses = responses;
        }

        @Override
        public Object callModel(AgentCallbackContext ctx, ModelContext context, List<ToolInfo> tools) {
            List<BaseMessage> messages = new ArrayList<>(context.getMessages(null, true));
            modelMessages.add(messages);
            return responses.remove();
        }

        @Override
        public List<AbilityManager.ExecutionResult> executeToolCall(AgentCallbackContext ctx,
                                                                    List<ToolCall> toolCalls,
                                                                    AgentSessionApi session,
                                                                    ModelContext context) {
            executionCount++;
            ToolCall call = toolCalls.get(0);
            ToolMessage message = new ToolMessage("tool completed", call.getId(), call.getName());
            if (executionCount > 1) {
                return List.of(new AbilityManager.ExecutionResult("tool completed", message));
            }
            if (kind == PendingKind.WORKFLOW) {
                WorkflowOutput interrupted = new WorkflowOutput(null, WorkflowExecutionState.INPUT_REQUIRED);
                return List.of(new AbilityManager.ExecutionResult(interrupted, message));
            }
            InterruptRequest request = new InterruptRequest("Approve tool", Map.of(), "");
            ToolInterruptException exception = new ToolInterruptException(request, call);
            return List.of(new AbilityManager.ExecutionResult(exception, message));
        }
    }

    private static final class StreamingScopeAgent extends ReActAgent {
        private final List<String> scopes = new ArrayList<>();
        private final List<String> sessionIds = new ArrayList<>();

        private StreamingScopeAgent() {
            super(new AgentCard("inner-scope-agent-" + UUID.randomUUID(),
                    "inner-scope-agent", "execution state test"));
            ReActAgentConfig config = new ReActAgentConfig();
            config.setPromptTemplate(List.of(Map.of("role", "system", "content", "System")));
            configure(config);
        }

        @Override
        public Object callModel(AgentCallbackContext ctx, ModelContext context, List<ToolInfo> tools) {
            scopes.add(ctx.getSession().executionScope().orElse(null));
            sessionIds.add(ctx.getSession().getSessionId());
            if (ctx.getInputs() instanceof InvokeInputs inputs && inputs.getQuery() instanceof InteractiveInput) {
                ctx.getSession().updateState(Map.of("resumed", true));
                return new AssistantMessage("resumed");
            }
            return new AssistantMessage("observed");
        }
    }

    private static final class ScopeObserver {
        private final List<String> scopes = new ArrayList<>();
        private final List<String> sessionIds = new ArrayList<>();

        public Map<String, Object> invoke(Map<String, Object> inputs, AgentSessionApi session) {
            scopes.add(session.executionScope().orElse(null));
            sessionIds.add(session.getSessionId());
            session.writeStream(new OutputSchema("answer", 0,
                    Map.of("output", "observed", "result_type", "answer")));
            return Map.of("output", "observed", "result_type", "answer");
        }
    }

    private static final class MinimalSession implements AgentSessionApi {
        @Override
        public String getSessionId() {
            return "minimal";
        }

        @Override
        public Object getState(String key) {
            return null;
        }

        @Override
        public void updateState(Map<String, Object> data) {
            throw new UnsupportedOperationException("State is not supported");
        }

        @Override
        public void writeStream(Object data) {
            throw new UnsupportedOperationException("Streaming is not supported");
        }

        @Override
        public Iterator<Object> streamIterator() {
            return List.of().iterator();
        }
    }
}
