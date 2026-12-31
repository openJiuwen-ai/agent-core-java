/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.tools.subagent;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.interaction.AgentInterrupt;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.kvcache.KVCacheSubagentLifecycle;
import com.openjiuwen.harness.subagent_runtime.SubagentControl;
import com.openjiuwen.harness.subagent_runtime.SubagentControlRegistry;
import com.openjiuwen.harness.subagent_runtime.SubagentTypeResolver;
import com.openjiuwen.harness.subagent_runtime.model.SpawnResult;
import com.openjiuwen.harness.subagent_runtime.model.WaitResult;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatusKind;
import com.openjiuwen.harness.subagent_runtime.tools.SubagentDispatchTool;
import com.openjiuwen.harness.tools.AbstractHarnessTool;
import com.openjiuwen.harness.tools.ToolOutput;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-shot task spawning tool.
 *
 * <p>Mirrors Python's {@code TaskTool} and {@code create_task_tool} in
 * {@code openjiuwen/harness/tools/subagent/task_tool.py}.</p>
 */
public class TaskTool extends AbstractHarnessTool implements SubagentDispatchTool {

    private static final Logger LOGGER = LoggerFactory.getLogger(TaskTool.class);

    /** Declared timeout for subagent tasks (matches the Python task_tool default). */
    public static final double DEFAULT_TASK_TIMEOUT_SECONDS = 720.0D;

    private final DeepAgent parentAgent;
    private final String language;
    private final TaskRunner taskRunner;
    private final Map<PendingTaskKey, PendingTask> pendingTasks = new ConcurrentHashMap<>();

    public TaskTool(TaskRunner taskRunner) {
        super(withTaskTimeout(toolCard("task_tool", "task_tool", "Run a subagent task.")));
        this.parentAgent = null;
        this.language = "cn";
        this.taskRunner = taskRunner;
    }

    public TaskTool(ToolCard card, DeepAgent parentAgent) {
        this(card, parentAgent, "cn");
    }

    public TaskTool(ToolCard card, DeepAgent parentAgent, String language) {
        super(withTaskTimeout(card == null ? toolCard("task_tool", "task_tool", "Run a subagent task.") : card));
        this.parentAgent = parentAgent;
        this.language = language == null || language.isBlank() ? "cn" : language;
        this.taskRunner = null;
    }

    /**
     * Declares the subagent timeout on the card so the ability manager honors it instead of
     * falling back to the shorter global default; existing declarations are preserved.
     *
     * @param card the tool card to annotate; must not be {@code null}
     * @return the same card, with the resilience timeout declared
     */
    private static ToolCard withTaskTimeout(ToolCard card) {
        Map<String, Object> properties = card.getProperties() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(card.getProperties());
        Object resilience = properties.get("resilience");
        Map<String, Object> resilienceMap = resilience instanceof Map<?, ?> existing
                ? new LinkedHashMap<>((Map<String, Object>) existing)
                : new LinkedHashMap<>();
        resilienceMap.putIfAbsent("timeout_s", DEFAULT_TASK_TIMEOUT_SECONDS);
        properties.put("resilience", resilienceMap);
        card.setProperties(properties);
        return card;
    }

    public static String buildSubSessionId(String parentSessionId, String subagentType) {
        return buildSubSessionId(parentSessionId, subagentType,
                KVCacheSubagentLifecycle.DEFAULT_STABLE_SUB_SESSION_TYPES);
    }

    /**
     * Build the sub-session id, honoring the configured stable sub-session
     * types: a type listed there reuses {@code parentSessionId + "_sub_" +
     * type} across calls so its cache identity stays stable, while every
     * other type gets a UUID suffix.
     *
     * @param parentSessionId parent product session id
     * @param subagentType requested subagent type
     * @param stableSubSessionTypes types configured for stable sub-session ids
     * @return sub-session id
     * @since 0.1.17
     */
    public static String buildSubSessionId(String parentSessionId, String subagentType,
            java.util.Collection<String> stableSubSessionTypes) {
        String normalizedType = stringValue(subagentType).trim();
        boolean isStableType = stableSubSessionTypes != null && stableSubSessionTypes.stream()
                .anyMatch(type -> type != null && type.strip().equals(normalizedType));
        if (isStableType) {
            return parentSessionId + "_sub_" + normalizedType;
        }
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return parentSessionId + "_sub_" + normalizedType + "_" + suffix;
    }

    /**
     * Build the provider-facing sub-session id with a parent scope digest.
     *
     * <p>Mirrors Python's {@code scope_sub_session_id} in
     * {@code kv_cache_subagent_lifecycle.py}: when the parent cache id differs
     * from the runtime parent session id (Team branch), append a short digest
     * so same-named children of different branches cannot collide on one
     * cache key.</p>
     *
     * @param subSessionId runtime sub-session id
     * @param runtimeParentSessionId runtime parent session id
     * @param parentCacheId provider-facing parent cache id
     * @return scoped sub-session id
     * @since 0.1.16
     */
    public static String scopeSubSessionId(String subSessionId, String runtimeParentSessionId,
            String parentCacheId) {
        return KVCacheSubagentLifecycle.scopeSubSessionId(
                subSessionId, runtimeParentSessionId, parentCacheId);
    }

    /**
     * Reports the subagent types this tool may dispatch to.
     *
     * <p>The synchronous task tool never carried a dispatch allowlist: it accepts any type the
     * parent declares, so {@code null} keeps that behaviour exactly and only lets the runtime list
     * tool describe the route without inventing a restriction.</p>
     *
     * @return {@code null}, meaning "every configured type is dispatchable"
     * @since 0.1.19
     */
    @Override
    public Collection<String> allowedSubagentTypes() {
        return null;
    }

    public static List<Tool> createTaskTool(DeepAgent parentAgent, String availableAgents, String language) {
        return createTaskTool(parentAgent, availableAgents, language, null);
    }

    public static List<Tool> createTaskTool(DeepAgent parentAgent, String availableAgents, String language,
                                            String agentId) {
        String resolvedId = agentId == null || agentId.isBlank() ? "task_tool" : agentId + "_task_tool";
        ToolCard card = toolCard("task_tool", "task_tool", "Run a subagent task.");
        card.setId(resolvedId);
        return new ArrayList<>(List.of(new TaskTool(card, parentAgent, language)));
    }

    @Override
    protected Object invokeInternal(Map<String, Object> inputs, Map<String, Object> kwargs) throws Exception {
        if (parentAgent == null) {
            return invokeLegacyRunner(inputs, kwargs);
        }
        Object session = kwargs == null ? null : kwargs.get("session");
        if (!(session instanceof AgentSessionApi parentSession)) {
            throw new IllegalArgumentException("TaskTool requires a valid session in kwargs");
        }
        String subagentType = requiredString(inputs, "subagent_type");
        String taskDescription = requiredString(inputs, "task_description");
        subagentType = SubagentTypeResolver.resolveSubagentTypeName(parentAgent, subagentType, null);
        if (isRuntimeMode()) {
            return runtimeDelegate(parentSession, subagentType, taskDescription);
        }
        Map<String, Object> extraInputs = extractExtraInputs(inputs);
        PendingTaskKey taskKey = new PendingTaskKey(parentSession.getSessionId(), subagentType, taskDescription);
        if (inputs.containsKey("query")) {
            return resumeSubagent(taskKey, subagentType, inputs.get("query"));
        }
        String subSessionId = deriveSubSessionId(parentSession, subagentType);
        PendingTask pendingTask = new PendingTask(subSessionId, extraInputs);
        if (pendingTasks.putIfAbsent(taskKey, pendingTask) != null) {
            throw new IllegalStateException("An identical subagent task is already pending");
        }
        return spawnSubagent(parentSession, subagentType, taskDescription, taskKey, pendingTask);
    }

    /**
     * Reports whether this parent delegates through the subagent runtime.
     *
     * @return {@code true} when the parent config enables the subagent runtime
     */
    private boolean isRuntimeMode() {
        return parentAgent != null
                && parentAgent.deepConfig() != null
                && parentAgent.deepConfig().isEnableSubagentRuntime();
    }

    /**
     * Runs one task through the runtime control instead of the synchronous child session.
     *
     * <p>{@code spawn} returns immediately and {@code waitFor} collects the terminal answer, so the
     * resulting payload keeps the historical {@code {output, agent_id}} shape while the quota,
     * events and persistence of the runtime own the execution. No pending task is recorded: the
     * runtime drives interrupts and follow-up input through {@code subagent_send_input}.</p>
     *
     * @param parentSession parent product session owning the runtime control
     * @param subagentType resolved subagent type name
     * @param taskDescription task description forwarded as the first turn query
     * @return tool output carrying {@code {output, agent_id}}, or a failure when the turn failed
     */
    private Object runtimeDelegate(AgentSessionApi parentSession, String subagentType, String taskDescription) {
        SubagentControl control = SubagentControlRegistry.getControl(parentAgent, parentSession);
        SpawnResult spawnResult = control.spawn(subagentType, taskDescription, null, null, null);
        String subagentId = spawnResult.subagentId();
        WaitResult waitResult = control.waitFor(List.of(subagentId), null);
        control.emitStatusUpdate(subagentId, parentSession);

        SubagentStatus status = waitResult.statuses().get(subagentId);
        if (status == null || status.kind() != SubagentStatusKind.COMPLETED) {
            String output = waitResult.results().getOrDefault(subagentId, "");
            String message = status == null || status.message() == null || status.message().isBlank()
                    ? "Subagent execution failed" : status.message();
            return ToolOutput.failure(output.isEmpty() ? message : output);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("output", waitResult.results().getOrDefault(subagentId, ""));
        data.put("agent_id", subagentId);
        return ToolOutput.success(data);
    }

    private String deriveSubSessionId(AgentSessionApi parentSession, String subagentType) {
        boolean isAffinityEnabled = KVCacheSubagentLifecycle.affinityEnabled(parentAgent);
        java.util.Collection<String> stableTypes = KVCacheSubagentLifecycle.stableSubSessionTypes(parentAgent);
        String subSessionId = buildSubSessionId(parentSession.getSessionId(), subagentType, stableTypes);
        if (!isAffinityEnabled) {
            return subSessionId;
        }
        // Scope the child id by the parent's cache identity so same-named
        // children of different Team branches cannot collide on one cache key.
        return KVCacheSubagentLifecycle.scopeSubSessionId(
                subSessionId,
                parentSession.getSessionId(),
                KVCacheSubagentLifecycle.resolveSubagentParentCacheId(parentSession));
    }

    private Object resumeSubagent(PendingTaskKey taskKey, String subagentType, Object query) {
        PendingTask pendingTask = pendingTasks.get(taskKey);
        if (pendingTask == null) {
            throw new IllegalStateException("No interrupted subagent task matches the resume arguments");
        }
        InteractiveInput interactiveInput = interactiveInput(query);
        if (!pendingTask.beginResume()) {
            throw new IllegalStateException("Subagent task is not awaiting resume");
        }
        return invokeSubagent(taskKey, pendingTask, subagentType, interactiveInput);
    }

    private static InteractiveInput interactiveInput(Object query) {
        if (query instanceof InteractiveInput input) {
            return input;
        }
        if (query instanceof Map<?, ?> map) {
            InteractiveInput input = new InteractiveInput();
            if (map.get("userInputs") instanceof Map<?, ?> userInputs) {
                input.setUserInputs(stringObjectMap(userInputs));
            }
            Object rawInputs = map.get("rawInputs");
            if (rawInputs != null) {
                input.setRawInputs(rawInputs);
            }
            return input;
        }
        throw new IllegalArgumentException("TaskTool resume query must be an InteractiveInput");
    }

    private Object spawnSubagent(AgentSessionApi parentSession, String subagentType, String taskDescription,
            PendingTaskKey taskKey, PendingTask pendingTask) {
        boolean isSetupComplete = false;
        try {
            DeepAgent subagent = createSubagent(subagentType, pendingTask.subSessionId);
            AgentSessionApi subSession = buildSubSession(parentSession, pendingTask.subSessionId, subagent.getCard());
            pendingTask.retain(parentSession, subagent, subSession);
            KVCacheSubagentLifecycle.prepareSubagent(parentAgent, subSession, subagentType).join();
            isSetupComplete = true;
        } finally {
            if (!isSetupComplete) {
                try {
                    if (pendingTask.subSession != null) {
                        KVCacheSubagentLifecycle.finishSubagent(
                                parentAgent, pendingTask.subSession, subagentType, false).join();
                    }
                } finally {
                    pendingTasks.remove(taskKey, pendingTask);
                }
            }
        }
        return invokeSubagent(taskKey, pendingTask, subagentType, taskDescription);
    }

    private DeepAgent createSubagent(String subagentType, String subSessionId) {
        try {
            return parentAgent.createSubagent(subagentType, subSessionId);
        } catch (IllegalArgumentException | IllegalStateException exception) {
            throw new IllegalStateException(
                    "Subagent " + subagentType + " creation failed: " + exception.getMessage(), exception);
        }
    }

    private Object invokeSubagent(PendingTaskKey taskKey, PendingTask pendingTask, String subagentType, Object query) {
        boolean isSucceeded = false;
        boolean isInterrupted = false;
        try {
            Map<String, Object> result = invokeSubagentWithStream(pendingTask, query);
            if (isInterruptResult(result)) {
                Map<String, Object> interruptResult = interruptResult(result, pendingTask.subagent);
                isInterrupted = true;
                pendingTask.awaitResume();
                return interruptResult;
            }
            if (isErrorResult(result)) {
                String errorOutput = stringValue(result.get("output"));
                return ToolOutput.failure(errorOutput.isEmpty()
                        ? "Subagent execution failed" : errorOutput);
            }
            isSucceeded = true;
            return ToolOutput.success(resultData(result, pendingTask.subagent));
        } catch (AgentInterrupt interrupt) {
            // A subagent interactive tool raised an interrupt that escaped the subagent's
            // invoke boundary. Convert it into a resumable interrupt result instead of
            // crashing the parent tool call (Python converts this in the stream consumer).
            Map<String, Object> interruptResult = interruptResultFromException(interrupt, pendingTask.subagent);
            isInterrupted = true;
            pendingTask.awaitResume();
            return interruptResult;
        } catch (CompletionException exception) {
            Throwable cause = exception.getCause() == null ? exception : exception.getCause();
            if (cause instanceof AgentInterrupt agentInterrupt) {
                Map<String, Object> interruptResult =
                        interruptResultFromException(agentInterrupt, pendingTask.subagent);
                isInterrupted = true;
                pendingTask.awaitResume();
                return interruptResult;
            }
            throw new IllegalStateException(
                    "Subagent " + subagentType + " execution failed: " + cause.getMessage(), cause);
        } catch (IllegalArgumentException | IllegalStateException exception) {
            throw new IllegalStateException(
                    "Subagent " + subagentType + " execution failed: " + exception.getMessage(), exception);
        } finally {
            if (!isInterrupted) {
                try {
                    KVCacheSubagentLifecycle.finishSubagent(
                            parentAgent, pendingTask.subSession, subagentType, isSucceeded).join();
                } finally {
                    pendingTasks.remove(taskKey, pendingTask);
                }
            }
        }
    }

    /**
     * Run the subagent while returning invoke-style output.
     *
     * <p>Mirrors Python's {@code _run_subagent_with_observable_stream}: when the
     * subagent provides its own stream channel (its class overrides
     * {@code stream(inputs, session)}), chunks (llm_output) are forwarded live to the
     * parent session so callers observe progress during subagent execution, and the
     * terminal answer chunk becomes the result map. Otherwise the plain
     * {@code invoke} path runs exactly once — mirroring Python's
     * {@code getattr(subagent, "stream", None)} duck-typing check.</p>
     *
     * <p>The capability check is required because {@link DeepAgent#stream} drives the
     * inner engine (ReActAgent) rather than the subclass's {@code invoke} override:
     * subagents that only implement {@code invoke} (third-party integrations, test
     * doubles) have no working stream channel, and calling the machinery would both
     * fail and mutate session state.</p>
     *
     * @param pendingTask pending subagent task holding the subagent and sub-session
     * @param query task description or resume InteractiveInput
     * @return invoke-style result map ({@code output}/{@code result_type}/{@code state})
     */
    private Map<String, Object> invokeSubagentWithStream(PendingTask pendingTask, Object query) {
        Map<String, Object> subagentInputs = buildSubagentInputs(pendingTask, query);
        if (!supportsOwnStreaming(pendingTask.subagent)) {
            return pendingTask.subagent.invoke(subagentInputs, pendingTask.subSession);
        }
        StreamConsumeState state = new StreamConsumeState();
        Iterator<Object> chunks = pendingTask.subagent.stream(subagentInputs, pendingTask.subSession);
        while (chunks.hasNext()) {
            consumeStreamChunk(state, chunks.next(), pendingTask);
        }
        if (state.terminalResult != null) {
            return state.terminalResult;
        }
        // A stream that reported an error chunk but never delivered a terminal
        // answer must not be disguised as a successful answer (Python raises
        // when the terminal result_type is error). The error chunk's own
        // output text takes precedence over the partial stream accumulation.
        if (state.hasError) {
            String errorOutput = state.errorOutput != null && !state.errorOutput.isEmpty()
                    ? state.errorOutput : state.outputParts.toString();
            return linkedMap(
                    "output", errorOutput,
                    "result_type", "error"
            );
        }
        return linkedMap(
                "output", state.outputParts.toString(),
                "result_type", "answer"
        );
    }

    /**
     * Detect whether the subagent provides its own stream channel, mirroring Python's
     * {@code callable(getattr(subagent, "stream", None))} check.
     *
     * <p>{@link DeepAgent#stream(Map, AgentSessionApi)} drives the inner engine rather
     * than the subclass's {@code invoke} override, so only subclasses that explicitly
     * override it are streamed. The lookup walks the class hierarchy up to
     * {@link DeepAgent} itself; the base implementation does not count.</p>
     *
     * @param subagent candidate subagent
     * @return true when the subagent class overrides {@code stream(inputs, session)}
     */
    private static boolean supportsOwnStreaming(DeepAgent subagent) {
        if (subagent == null) {
            return false;
        }
        Class<?> type = subagent.getClass();
        while (type != null && type != DeepAgent.class) {
            try {
                type.getDeclaredMethod("stream", Map.class, AgentSessionApi.class);
                return true;
            } catch (NoSuchMethodException ignored) {
                type = type.getSuperclass();
            }
        }
        return false;
    }

    /** Mutable accumulator for one subagent stream consumption. */
    private static final class StreamConsumeState {
        private final StringBuilder outputParts = new StringBuilder();
        private boolean hasLlmOutput;
        private boolean hasError;
        private String errorOutput;
        private Map<String, Object> terminalResult;
    }

    /**
     * Consume one stream chunk: forward llm_output to the parent session live and
     * capture the terminal answer / interaction payload.
     *
     * @param state consumption accumulator
     * @param chunk raw stream chunk (OutputSchema or Map)
     * @param pendingTask pending subagent task
     */
    private void consumeStreamChunk(StreamConsumeState state, Object chunk, PendingTask pendingTask) {
        if (chunk instanceof OutputSchema outputSchema) {
            String type = stringValue(outputSchema.getType());
            Object payload = outputSchema.getPayload();
            switch (type) {
                case "llm_output" -> {
                    String content = stringContent(payload);
                    if (!content.isEmpty()) {
                        state.outputParts.append(content);
                        state.hasLlmOutput = true;
                        forwardChunkToParent(pendingTask, outputSchema);
                    }
                }
                case "answer" -> {
                    Map<String, Object> terminal = unwrapAnswerPayload(payload, state.outputParts.toString());
                    if (terminal != null) {
                        state.terminalResult = terminal;
                    }
                }
                case "interaction", "__interaction__" -> {
                    // Terminal interaction chunk: the subagent awaits user input.
                    // Both type spellings exist (InterruptConstants.INTERACTION / CliRenderer).
                    state.terminalResult = interruptResultFromInteraction(outputSchema, pendingTask.subagent);
                }
                case "error" -> {
                    state.hasError = true;
                    String errorText = stringContent(payload);
                    if (!errorText.isEmpty()) {
                        state.errorOutput = errorText;
                    }
                }
                default -> forwardChunkToParent(pendingTask, outputSchema);
            }
            return;
        }
        if (chunk instanceof Map<?, ?> map) {
            Map<String, Object> payload = stringObjectMap(map);
            Object resultType = payload.get("result_type");
            if ("interrupt".equals(resultType)) {
                state.terminalResult = interruptResult(payload, pendingTask.subagent);
                return;
            }
            if ("answer".equals(resultType) || "answer".equals(stringValue(payload.get("type")))) {
                state.terminalResult = unwrapAnswerPayload(payload, state.outputParts.toString());
                return;
            }
            if ("error".equals(resultType) || "error".equals(stringValue(payload.get("type")))) {
                state.hasError = true;
                String errorText = payload.containsKey("content")
                        ? stringContent(payload.get("content"))
                        : stringContent(payload.get("output"));
                if (!errorText.isEmpty()) {
                    state.errorOutput = errorText;
                }
                return;
            }
            String content = payload.containsKey("content")
                    ? stringContent(payload.get("content"))
                    : stringContent(payload.get("output"));
            if (!content.isEmpty()) {
                state.outputParts.append(content);
                state.hasLlmOutput = true;
                // Bare Map chunks carry the same llm_output semantics; forward
                // them live so parent-side observers see the full progress.
                forwardChunkToParent(pendingTask,
                        new OutputSchema("llm_output", state.outputParts.length(), Map.of("content", content)));
            }
        }
    }

    /**
     * Unwrap an answer chunk payload into the invoke-style terminal result.
     *
     * <p>{@code DeepAgent.writeTopLevelStreamResult} nests the whole result map under
     * {@code output}; unwrap it so the returned map carries the real output text and
     * result type (which may be {@code cancelled} or an error envelope).</p>
     *
     * @param payload answer chunk payload
     * @param streamedOutput joined llm_output text, used when the payload has no output
     * @return terminal result map, or null when the payload carries nothing usable
     */
    private static Map<String, Object> unwrapAnswerPayload(Object payload, String streamedOutput) {
        Map<String, Object> terminal = payloadMap(payload);
        Object output = terminal.get("output");
        if (output instanceof Map<?, ?> nested) {
            Map<String, Object> merged = stringObjectMap(nested);
            merged.putIfAbsent("result_type", "answer");
            return merged;
        }
        terminal.putIfAbsent("result_type", "answer");
        terminal.putIfAbsent("output", streamedOutput);
        return terminal;
    }

    private void forwardChunkToParent(PendingTask pendingTask, OutputSchema chunk) {
        if (pendingTask.parentSession != null) {
            pendingTask.parentSession.writeStream(chunk);
        }
    }

    private static String stringContent(Object payload) {
        if (payload instanceof String text) {
            return text;
        }
        if (payload instanceof Map<?, ?> map) {
            Object content = map.get("content");
            if (content instanceof String text) {
                return text;
            }
        }
        return "";
    }

    private static Map<String, Object> payloadMap(Object payload) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (payload instanceof Map<?, ?> map) {
            map.forEach((key, value) -> result.put(String.valueOf(key), value));
        }
        return result;
    }

    /**
     * Build the subagent inputs, aligning with Python's {@code _build_subagent_inputs}:
     * the caller's extra fields are nested under {@code run.context.extra} so subagents
     * receive the full invocation context.
     *
     * @param pendingTask pending subagent task holding the extracted extra inputs
     * @param query task description or resume InteractiveInput
     * @return subagent inputs
     */
    private Map<String, Object> buildSubagentInputs(PendingTask pendingTask, Object query) {
        Map<String, Object> subagentInputs = linkedMap(
                "query", query,
                "conversation_id", pendingTask.subSessionId
        );
        Map<String, Object> extraInputs = pendingTask.extraInputs;
        if (extraInputs != null && !extraInputs.isEmpty()) {
            Map<String, Object> contextExtra = new LinkedHashMap<>(extraInputs);
            Map<String, Object> context = linkedMap("extra", contextExtra);
            subagentInputs.put("run", linkedMap("context", context));
        }
        return subagentInputs;
    }

    /**
     * Extract caller-supplied extra inputs (everything beyond the reserved keys) so
     * they can be forwarded into the subagent's run context.
     *
     * @param inputs raw task_tool inputs
     * @return extra inputs map, possibly empty
     */
    private static Map<String, Object> extractExtraInputs(Map<String, Object> inputs) {
        Map<String, Object> extra = new LinkedHashMap<>();
        if (inputs == null) {
            return extra;
        }
        Set<String> reserved = Set.of("subagent_type", "task_description", "query", "resume_task_id");
        for (Map.Entry<String, Object> entry : inputs.entrySet()) {
            if (!reserved.contains(entry.getKey())) {
                extra.put(entry.getKey(), entry.getValue());
            }
        }
        return extra;
    }

    /**
     * Build an interrupt result map from an escaped interrupt exception, so the parent
     * agent's tool framework ({@code ToolInterruptHandler.isSubAgentInterrupt}) can
     * register and resume it.
     *
     * @param interrupt escaped interrupt
     * @param subagent interrupted subagent
     * @return interrupt result map with interrupt_ids
     */
    private static Map<String, Object> interruptResultFromException(AgentInterrupt interrupt, DeepAgent subagent) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("output", interrupt.getMessage() == null ? "" : interrupt.getMessage());
        data.put("agent_id", subagent.getCard().getId());
        data.put("result_type", "interrupt");
        data.put("state", List.of());
        data.put("interrupt_ids", List.of());
        return data;
    }

    /**
     * Build an interrupt result map from a terminal interaction chunk, including the
     * interaction id so the parent framework can resume the exact subagent interaction.
     *
     * @param outputSchema terminal interaction chunk
     * @param subagent interrupted subagent
     * @return interrupt result map with interrupt_ids
     */
    private static Map<String, Object> interruptResultFromInteraction(OutputSchema outputSchema, DeepAgent subagent) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("output", "");
        data.put("agent_id", subagent.getCard().getId());
        data.put("result_type", "interrupt");
        List<String> interruptIds = new ArrayList<>();
        List<Object> states = new ArrayList<>();
        Object payload = outputSchema.getPayload();
        if (payload instanceof InteractionOutput interactionOutput) {
            if (interactionOutput.getId() != null) {
                interruptIds.add(interactionOutput.getId());
            }
            states.add(outputSchema);
        } else if (payload instanceof Map<?, ?> payloadMap) {
            Object id = payloadMap.get("id");
            if (id != null) {
                interruptIds.add(String.valueOf(id));
            }
            states.add(outputSchema);
        } else {
            LOGGER.debug("Interaction chunk payload is neither InteractionOutput nor Map: {}",
                    payload == null ? "null" : payload.getClass().getName());
        }
        data.put("state", states);
        data.put("interrupt_ids", interruptIds);
        return data;
    }

    private static boolean isInterruptResult(Map<String, Object> result) {
        return result != null && "interrupt".equals(result.get("result_type"));
    }

    private static boolean isErrorResult(Map<String, Object> result) {
        return result != null && "error".equals(result.get("result_type"));
    }

    private static Map<String, Object> resultData(Map<String, Object> result, DeepAgent subagent) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("output", stringValue(result == null ? null : result.getOrDefault("output", "")));
        data.put("agent_id", subagent.getCard().getId());
        return data;
    }

    private static Map<String, Object> interruptResult(Map<String, Object> result, DeepAgent subagent) {
        Map<String, Object> data = resultData(result, subagent);
        data.put("result_type", result.get("result_type"));
        data.put("state", result.get("state"));
        // interrupt_ids must always be present: the parent framework's
        // ToolInterruptHandler.isSubAgentInterrupt requires it to register the resume.
        Object interruptIds = result.get("interrupt_ids");
        data.put("interrupt_ids", interruptIds == null ? new ArrayList<>() : interruptIds);
        return data;
    }

    /**
     * Build the child session for one TaskTool call with KVC inheritance.
     *
     * @param parentSession parent product session
     * @param subSessionId runtime sub-session id
     * @param card child agent card
     * @return child session (never {@code null}); without affinity it is a
     *         plain self-keyed session
     */
    private static AgentSessionApi buildSubSession(AgentSessionApi parentSession, String subSessionId, Object card) {
        java.util.Optional<com.openjiuwen.core.singleagent.kvcache.KVCacheChildSession.ChildSessionKwargs> inheritance =
                com.openjiuwen.core.singleagent.kvcache.KVCacheChildSession.buildChildSessionKwargs(parentSession);
        if (inheritance.isEmpty()) {
            AgentSession child = AgentSession.createAgentSession(subSessionId, parentSession.getEnvs(), card);
            child.withTenantContext(parentSession.getTenantContext());
            return child;
        }
        return KVCacheSubagentLifecycle.createSubagentSession(
                parentSession,
                subSessionId,
                inheritance.get().parentSessionId(),
                null
        );
    }

    private Object invokeLegacyRunner(Map<String, Object> inputs, Map<String, Object> kwargs) throws Exception {
        String prompt = requiredString(inputs, "prompt");
        String description = stringValue(inputs == null ? null : inputs.get("description"));
        if (taskRunner == null) {
            return ToolOutput.failure("task runner is not configured");
        }
        return ToolOutput.success(taskRunner.run(description, prompt, inputs == null ? Map.of() : inputs,
                kwargs == null ? Map.of() : kwargs));
    }

    /**
     * Java boundary for Python's subagent task execution in
     * {@code openjiuwen/harness/tools/subagent/task_tool.py}.
     */
    @FunctionalInterface
    public interface TaskRunner {
        Map<String, Object> run(String description, String prompt, Map<String, Object> inputs,
                                Map<String, Object> kwargs) throws Exception;
    }

    private record PendingTaskKey(String parentSessionId, String subagentType, String taskDescription) {
    }

    private static final class PendingTask {
        private final String subSessionId;
        private final Map<String, Object> extraInputs;
        private final AtomicBoolean awaitingResume = new AtomicBoolean();
        private AgentSessionApi parentSession;
        private DeepAgent subagent;
        private AgentSessionApi subSession;

        private PendingTask(String subSessionId) {
            this(subSessionId, Map.of());
        }

        private PendingTask(String subSessionId, Map<String, Object> extraInputs) {
            this.subSessionId = subSessionId;
            this.extraInputs = extraInputs == null ? Map.of() : extraInputs;
        }

        private void retain(AgentSessionApi parentSession, DeepAgent subagent, AgentSessionApi subSession) {
            this.parentSession = parentSession;
            this.subagent = subagent;
            this.subSession = subSession;
        }

        private void awaitResume() {
            awaitingResume.set(true);
        }

        private boolean beginResume() {
            return awaitingResume.compareAndSet(true, false);
        }
    }
}
