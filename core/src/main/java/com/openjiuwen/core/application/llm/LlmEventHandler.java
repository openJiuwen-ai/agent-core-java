/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.application.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.type.MapType;
import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.schema.Param;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.context.schema.OffloadMessages;
import com.openjiuwen.core.controller.modules.EventHandler;
import com.openjiuwen.core.controller.modules.EventHandlerInput;
import com.openjiuwen.core.controller.schema.DataFrame;
import com.openjiuwen.core.controller.schema.Event;
import com.openjiuwen.core.controller.schema.InputEvent;
import com.openjiuwen.core.controller.schema.Task;
import com.openjiuwen.core.controller.schema.TaskStatus;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.modelclients.ModelTimeoutResolver;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.spi.memory.MemoryRuntime;
import com.openjiuwen.spi.memory.MemoryRuntimeResolver;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.legacy.config.LegacyReActAgentConfig;
import com.openjiuwen.core.singleagent.legacy.schema.PluginSchema;
import com.openjiuwen.core.singleagent.legacy.schema.WorkflowSchema;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.foundation.llm.schema.ContextMessageOrigin;
import com.openjiuwen.core.context.context.ContextUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LLM Controller - ReAct style event handler based on EventHandler.
 *
 * <p>Core responsibilities:
 * <ol>
 *   <li>Receive user input and invoke LLM reasoning to generate tasks</li>
 *   <li>Execute tasks (plugin/workflow)</li>
 *   <li>After task completion, invoke LLM reasoning again to decide next step</li>
 *   <li>Loop until problem solved or max iteration reached</li>
 * </ol>
 *
 * <p>Mirrors Python's {@code LLMController} in
 * {@code openjiuwen/core/application/llm_agent/llm_controller.py}.</p>
 */
public class LlmEventHandler extends EventHandler {
    private static final String INTERACTION = "__interaction__";
    private static final String LLM_OUTPUT = "llm_output";
    private static final String STATE_KEY = "llm_controller";
    private static final Pattern INTERACTION_INTERRUPT_PATTERN = Pattern.compile(
            "OutputSchema\\{type='__interaction__', index=(\\d+), "
                    + "payload=InteractionOutput\\{id='([^']*)', value=(.*?), metadata=\\{.*?}}}",
            Pattern.DOTALL);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final MapType STRING_OBJECT_MAP_TYPE =
            OBJECT_MAPPER.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class);

    private final LegacyReActAgentConfig agentConfig;
    private final ContextEngine appContextEngine;
    private final boolean enableLongTermMem;
    private final boolean enableFragmentMemory;
    private final boolean enableSummaryMemory;
    private final boolean enableMemVariables;
    private final boolean enableMemory;
    private final MemoryRuntime memoryRuntime;

    /**
     * Create an event handler for an LLM agent.
     *
     * @param agentConfig agent configuration
     * @param contextEngine context engine used to build model context
     */
    public LlmEventHandler(LegacyReActAgentConfig agentConfig, ContextEngine contextEngine) {
        this.agentConfig = agentConfig;
        this.appContextEngine = contextEngine;
        this.enableLongTermMem = agentConfig.getAgentMemoryConfig().isEnableLongTermMem();
        this.enableFragmentMemory = agentConfig.getAgentMemoryConfig().isEnableFragmentMemory();
        this.enableSummaryMemory = agentConfig.getAgentMemoryConfig().isEnableSummaryMemory();
        this.enableMemVariables = !agentConfig.getAgentMemoryConfig().getMemVariables().isEmpty();
        String memoryScopeId = agentConfig.getMemoryScopeId();
        this.enableMemory = memoryScopeId != null && !memoryScopeId.isEmpty()
                && (enableLongTermMem || enableMemVariables);
        this.memoryRuntime = enableMemory ? MemoryRuntimeResolver.require() : null;
    }

    // ==================== EventHandler Implementation ====================

    /**
     * Handle user input events and enter the ReAct execution flow.
     *
     * @param inputs event handler inputs
     * @return controller output payload
     */
    @Override
    public Map<String, Object> handleInput(EventHandlerInput inputs) {
        Event event = inputs.getEvent();
        AgentSessionApi session = inputs.getSession();

        try {
            return handleUserInput(event, session);
        } catch (BaseError e) {
            throw e;
        } catch (Exception e) {
            Loggers.CONTROLLER.error("Error in handling message: {}", e.getMessage());
            throw ErrorHelper.buildError(
                    StatusCode.AGENT_CONTROLLER_RUNTIME_ERROR,
                    "error_msg", e.getMessage()
            );
        }
    }

    /**
     * 这里不改成 Optional，因为 EventHandler 的继承契约已将该覆写方法固定为返回 Map。
     */
    @Override
    public Map<String, Object> handleTaskInteraction(EventHandlerInput inputs) {
        Loggers.CONTROLLER.info("Task interaction received");
        return null;
    }

    /**
     * 这里不改成 Optional，因为 EventHandler 的继承契约已将该覆写方法固定为返回 Map。
     */
    @Override
    public Map<String, Object> handleTaskCompletion(EventHandlerInput inputs) {
        Loggers.CONTROLLER.info("Task completion received");
        return null;
    }

    /**
     * 这里不改成 Optional，因为 EventHandler 的继承契约已将该覆写方法固定为返回 Map。
     */
    @Override
    public Map<String, Object> handleTaskFailed(EventHandlerInput inputs) {
        Loggers.CONTROLLER.info("Task failed received");
        return null;
    }

    /**
     * Update the prompt template stored on the agent config.
     *
     * @param promptTemplate prompt template messages
     */
    public void setPromptTemplate(List<? extends Map<String, ?>> promptTemplate) {
        agentConfig.setPromptTemplate(copyPromptTemplate(promptTemplate));
    }

    // ==================== Core Logic ====================

    /**
     * Handle user input - ReAct core: LLM reasoning to generate plan.
     *
     * <p>Process:
     * <ol>
     *   <li>Add user message to conversation history</li>
     *   <li>Call LLM reasoning to generate task plan</li>
     *   <li>Execute tasks in ReAct loop</li>
     * </ol>
     */
    private Map<String, Object> handleUserInput(Event event, AgentSessionApi session) {
        String displayContent = getDisplayContent(event);

        // Add user message to context
        ModelContext context = appContextEngine.createContext(null, session);
        context.addMessages(ContextMessageOrigin.markRealUser(new UserMessage(displayContent)));

        // Check for InteractiveInput fast path (resume from interruption)
        InteractiveInput interactiveInput = extractInteractiveInput(event);
        if (interactiveInput != null && interactiveInput.getUserInputs() != null
                && !interactiveInput.getUserInputs().isEmpty()) {
            ResumeResult resume = findInterruptedTaskByNodeId(interactiveInput, session).orElse(null);
            if (resume != null) {
                Loggers.CONTROLLER.info(
                        "Resuming interrupted workflow from InteractiveInput, "
                                + "remaining tasks: {}, saved_iteration: {}",
                        resume.remainingTasks.size(), resume.savedIteration
                );

                context.addMessages(resume.aiMessage);

                // Update first task with user input
                Task interruptedTask = resume.remainingTasks.get(0);
                setTaskArguments(interruptedTask, withWorkflowInputAliases(interactiveInput));
                interruptedTask.setStatus(TaskStatus.INPUT_REQUIRED);

                int initialIteration = resumeStartIteration(resume.savedIteration);
                Map<String, Object> exceeded = maxIterationExceededResult(initialIteration, session);
                if (exceeded != null) {
                    return exceeded;
                }
                return executeReactLoop(resume.remainingTasks, session, initialIteration,
                        resume.aiMessage, context);
            }
            Loggers.CONTROLLER.warning(
                    "Given Interactive input, but no interrupted task found, falling through to normal LLM detection"
            );
        }

        // Normal path: Call LLM to generate plans
        LlmPlanResult planResult = generatePlanFromLlm(event, session, context);

        if (planResult.tasks.isEmpty()) {
            Loggers.CONTROLLER.info("ReAct Iteration: 1 end, No task is generated");
            Map<String, Object> finalResult = sendFinalStream(planResult.llmOutput.getContentAsString(), session);
            return unwrapResult(finalResult);
        }

        // Check for workflow task resumption
        int initialIteration = 1;
        Optional<Task> workflowTask = resolveWorkflowFromTasks(planResult.tasks);
        if (workflowTask.isPresent()) {
            ResumeResult resume = findInterruptedTask(workflowTask.get(), session).orElse(null);
            if (resume != null) {
                Loggers.CONTROLLER.info(
                        "Resuming interrupted workflow task: {}, last iteration: {}",
                        workflowTask.get().getDescription(), resume.savedIteration
                );

                if (planResult.llmOutput.getToolCalls() != null
                        && !planResult.llmOutput.getToolCalls().isEmpty()) {
                    String newToolCallId = planResult.llmOutput.getToolCalls().get(0).getId();
                    String oldTaskId = resume.remainingTasks.get(0).getTaskId();
                    resume.remainingTasks.get(0).setTaskId(newToolCallId);
                    Loggers.CONTROLLER.info("Updated task_id from {} to {} for resume",
                            oldTaskId, newToolCallId);
                }

                Task interrupted = resume.remainingTasks.get(0);
                if (interactiveInput != null) {
                    setTaskArguments(interrupted, withWorkflowInputAliases(interactiveInput));
                } else {
                    String query = getDisplayContent(event);
                    setTaskArguments(interrupted, withWorkflowInputAliases(
                            buildResumeInteractiveInput(query, resume.componentIds)));
                }
                interrupted.setStatus(TaskStatus.INPUT_REQUIRED);

                int resumeIteration = resumeStartIteration(resume.savedIteration);
                Map<String, Object> exceeded = maxIterationExceededResult(resumeIteration, session);
                if (exceeded != null) {
                    return exceeded;
                }
                return executeReactLoop(resume.remainingTasks, session, resumeIteration,
                        resume.aiMessage, context);
            }
        }

        return executeReactLoop(planResult.tasks, session, initialIteration,
                planResult.llmOutput, context);
    }

    /**
     * Execute ReAct loop with explicit iteration - NO RECURSION.
     */
    private Map<String, Object> executeReactLoop(
            List<Task> tasks, AgentSessionApi session, int initialIteration,
            AssistantMessage aiMessage, ModelContext context) {

        int maxIteration = agentConfig.getConstrain().getMaxIteration();
        int iteration = initialIteration;
        List<Task> currentTasks = tasks;
        AssistantMessage currentAiMessage = aiMessage;
        TaskExecutionResult lastResult = null;

        while (!currentTasks.isEmpty() && iteration <= maxIteration) {
            Loggers.CONTROLLER.info("ReAct Iteration: {} / {}", iteration, maxIteration);

            for (int idx = 0; idx < currentTasks.size(); idx++) {
                Task task = currentTasks.get(idx);
                Loggers.CONTROLLER.info("Executing task {}, type: {}, index: {}/{}",
                        task.getTaskId(), task.getTaskType(), idx + 1, currentTasks.size());

                lastResult = executeTask(task, session, context);

                // Handle interruption
                if (lastResult.status == TaskStatus.INPUT_REQUIRED) {
                    Loggers.CONTROLLER.info("Task interrupted at index {}, stopping ReAct loop", idx + 1);
                    List<Task> remainingTasks = new ArrayList<>(currentTasks.subList(idx, currentTasks.size()));

                    TaskInterruptionState state = new TaskInterruptionState(
                            task, session, currentAiMessage, remainingTasks,
                            lastResult.output, iteration
                    );
                    return handleTaskInterrupted(state, context);
                }

                // Handle error
                if (lastResult.status == TaskStatus.FAILED) {
                    Loggers.CONTROLLER.error("Task failed: {}", lastResult.errorMessage);
                    handleTaskError(lastResult.errorMessage, session, task, context);
                    continue;
                }

                // Task completed
                if (lastResult.status == TaskStatus.COMPLETED) {
                    postTaskCompletion(task, lastResult, session, context);
                }
            }

            // All tasks completed, generate next plan
            Loggers.CONTROLLER.info("All tasks completed, generating next plan");
            Task lastTask = currentTasks.get(currentTasks.size() - 1);

            LlmPlanResult nextPlan = generatePlanFromLlm(null, session, context);

            if (nextPlan.tasks.isEmpty()) {
                Loggers.CONTROLLER.info("No new tasks generated, ReAct loop completed");
                Map<String, Object> finalResult = sendFinalStream(nextPlan.llmOutput.getContentAsString(), session);
                return unwrapResult(finalResult);
            }

            currentTasks = nextPlan.tasks;
            currentAiMessage = nextPlan.llmOutput;
            iteration++;
        }

        Loggers.CONTROLLER.warning("Exceeded max iteration {}, stopping ReAct loop", maxIteration);
        Map<String, Object> result = new HashMap<>();
        result.put("output", "Maximum iteration reached");
        result.put("result_type", "answer");
        return result;
    }

    // ==================== Task Execution ====================

    private TaskExecutionResult executeTask(Task task, AgentSessionApi session, ModelContext context) {
        try {
            String taskType = task.getTaskType();
            if ("workflow".equals(taskType)) {
                return executeWorkflowTask(task, session, context);
            } else if ("plugin".equals(taskType)) {
                return executePluginTask(task, session, context);
            } else {
                Loggers.CONTROLLER.warning("Unknown task type: {}", taskType);
                throw ErrorHelper.buildError(StatusCode.AGENT_CONTROLLER_RUNTIME_ERROR,
                        "error_msg", "Unknown task type: " + taskType);
            }
        } catch (BaseError e) {
            if (e.getCode() == StatusCode.AGENT_TOOL_NOT_FOUND.getCode()) {
                throw e;
            }
            Optional<TaskExecutionResult> recovered = recoverInteractionInterrupt(e, task);
            if (recovered.isPresent()) {
                return recovered.get();
            }
            Loggers.CONTROLLER.error("Error executing task {}: {}", task.getTaskId(), e.getMessage());
            return new TaskExecutionResult(TaskStatus.FAILED, null, e.getMessage(), null);
        } catch (Exception e) {
            Optional<TaskExecutionResult> recovered = recoverInteractionInterrupt(e, task);
            if (recovered.isPresent()) {
                return recovered.get();
            }
            Loggers.CONTROLLER.error("Error executing task {}: {}", task.getTaskId(), e.getMessage());
            return new TaskExecutionResult(TaskStatus.FAILED, null, e.getMessage(), null);
        }
    }

    private TaskExecutionResult executeWorkflowTask(Task task, AgentSessionApi session, ModelContext context) {
        String workflowId = getWorkflowIdFromTask(task).orElse(null);
        if (workflowId == null || workflowId.isBlank()) {
            throw ErrorHelper.buildError(StatusCode.AGENT_TOOL_NOT_FOUND,
                    "error_msg", "workflow '" + task.getDescription() + "' is not registered");
        }
        boolean isResume = task.getStatus() == TaskStatus.INPUT_REQUIRED;
        Loggers.CONTROLLER.info("Executing workflow: {}, is_resume={}", workflowId, isResume);
        task.setStatus(TaskStatus.WORKING);

        Object inputs = getTaskArguments(task);
        ModelContext workflowContext = appContextEngine.getContext(workflowId, session.getSessionId());
        if (workflowContext == null) {
            workflowContext = appContextEngine.createContext(workflowId, session);
        }
        Object result = Runner.runWorkflow(workflowId, inputs, session, workflowContext, Map.of())
                .toCompletableFuture()
                .join();

        boolean isInterrupted = isWorkflowInterrupted(result);
        Loggers.CONTROLLER.info("Workflow result: interrupted={}", isInterrupted);

        if (isInterrupted) {
            List<Object> streamData = prepareWorkflowStreamData(result);
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("workflow_id", workflowId);
            return new TaskExecutionResult(TaskStatus.INPUT_REQUIRED, streamData, null, metadata);
        } else {
            Map<String, Object> payload = new HashMap<>();
            payload.put("output", result);
            payload.put("result_type", "answer");
            List<Object> streamData = List.of(new OutputSchema("workflow_final", 0, payload));
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("workflow_id", workflowId);
            return new TaskExecutionResult(TaskStatus.COMPLETED, streamData, null, metadata);
        }
    }

    private TaskExecutionResult executePluginTask(Task task, AgentSessionApi session, ModelContext context) {
        String toolName = task.getDescription();
        Optional<String> workflowId = resolveWorkflowIdByName(toolName);
        if (workflowId.isPresent()) {
            putTaskMetadata(task, "target_id", workflowId.get());
            Loggers.CONTROLLER.info("Executing plugin-routed workflow: {} -> {}", toolName, workflowId.get());
            return executeWorkflowTask(task, session, context);
        }

        String toolId = findPluginIdByName(toolName).orElse(null);
        String resolvedToolId = toolId != null ? toolId : toolName;

        Object tool = Runner.resourceMgr().getTool(resolvedToolId);
        if (tool == null) {
            tool = Runner.resourceMgr().getTool(toolName);
        }
        boolean abilityHasTool = false;
        if (abilityManager instanceof AbilityManager manager) {
            abilityHasTool = manager.listToolInfo().stream()
                    .anyMatch(info -> toolName.equals(info.getName()));
        }
        if (tool == null && !abilityHasTool) {
            throw ErrorHelper.buildError(StatusCode.AGENT_TOOL_NOT_FOUND,
                    "error_msg", "tool '" + toolName + "' is not registered");
        }

        Loggers.CONTROLLER.info("Executing plugin: {}", toolName);

        ToolMessage toolMessage;
        Object toolResult;
        ToolCall toolCall = ToolCall.builder()
                .id(task.getTaskId())
                .name(toolName)
                .arguments(serializeTaskArguments(getTaskArguments(task)))
                .build();
        if (abilityManager instanceof AbilityManager manager) {
            List<AbilityManager.ExecutionResult> results = manager.execute(toolCall);
            if (results.isEmpty()) {
                toolResult = null;
                toolMessage = new ToolMessage("", task.getTaskId(), toolName);
            } else {
                AbilityManager.ExecutionResult result = results.get(0);
                toolResult = result.result();
                toolMessage = result.toolMessage();
                logToolMessageError(toolName, toolMessage);
            }
        } else {
            Map<String, Object> toolArgs = castArguments(getTaskArguments(task));
            try {
                toolResult = ((com.openjiuwen.core.foundation.tool.Tool) tool).invoke(toolArgs, Map.of());
            } catch (Exception e) {
                Loggers.CONTROLLER.error("tool execution error for {}: {}", toolName, e.getMessage());
                throw ErrorHelper.buildError(StatusCode.AGENT_CONTROLLER_RUNTIME_ERROR,
                        "error_msg", "Tool execution error: " + e.getMessage());
            }
            toolMessage = new ToolMessage(AbilityManager.buildToolMessageContent(toolResult),
                    task.getTaskId(), toolName);
        }
        Loggers.CONTROLLER.info("Tool result: {}", toolResult);

        Map<String, Object> payload = new HashMap<>();
        payload.put("output", toolResult);
        payload.put("result_type", "answer");
        List<Object> streamData = List.of(new OutputSchema("plugin_final", 0, payload));
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("tool_name", toolName);
        metadata.put("tool_message", toolMessage);
        return new TaskExecutionResult(TaskStatus.COMPLETED, streamData, null, metadata);
    }

    // ==================== Interruption Handling ====================

    private Map<String, Object> handleTaskInterrupted(TaskInterruptionState interruptionState, ModelContext context) {
        interruptTask(interruptionState);

        // Add mock tool message to context
        ToolMessage mockToolMsg = new ToolMessage(
                "[INTERRUPTED - Waiting for user input]",
                interruptionState.getTask().getTaskId()
        );
        context.addMessages(mockToolMsg);
        Loggers.CONTROLLER.info("Task interrupted, saved state for later resumption");

        List<Object> firstInterrupt = getFirstInterrupt(interruptionState.getInteractionData());

        // Write interrupted stream data
        writeMessageStreamData(firstInterrupt, interruptionState.getSession());

        return unwrapResult(firstInterrupt);
    }

    private void interruptTask(TaskInterruptionState interruptionState) {
        Task task = interruptionState.getTask();
        String workflowId = ensureWorkflowId(task);
        task.setStatus(TaskStatus.INPUT_REQUIRED);

        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) interruptionState.getSession().getState(STATE_KEY);
        if (state == null) {
            state = new HashMap<>();
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> interruptedTasks = (Map<String, Object>) state.computeIfAbsent(
                "interrupted_tasks", k -> new HashMap<>());

        List<String> componentIds = extractComponentIdsFromInteractionData(
                interruptionState.getInteractionData());
        String stateKey = workflowId.replace('.', '_');

        Map<String, Object> taskInfo = new HashMap<>();
        taskInfo.put("ai_message", interruptionState.getAiMessage().toApiFormat());
        taskInfo.put("remaining_tasks", serializeTaskList(interruptionState.getRemainingTasks()));
        taskInfo.put("component_ids", componentIds);
        taskInfo.put("iteration", interruptionState.getCurrentIteration());
        interruptedTasks.put(stateKey, taskInfo);

        replaceControllerState(interruptionState.getSession(), state);

        Loggers.CONTROLLER.info("Task interrupted: workflow={}, state_key={}, remaining_tasks={}",
                workflowId, stateKey, interruptionState.getRemainingTasks().size());
    }

    private void handleTaskError(String errorMsg, AgentSessionApi session, Task task,
                                 ModelContext context) {
        Loggers.CONTROLLER.error("Task execution error: {}", errorMsg);

        ToolMessage errorToolMsg = new ToolMessage("[FAILED - " + errorMsg + "]", task.getTaskId());
        context.addMessages(errorToolMsg);

        sendErrorStream(errorMsg, session);
    }

    private Optional<TaskExecutionResult> recoverInteractionInterrupt(Throwable error, Task task) {
        String text = throwableText(error);
        if (!text.contains("GraphInterrupt") || !text.contains("OutputSchema{type='__interaction__'")) {
            return Optional.empty();
        }
        List<Object> chunks = parseInteractionInterruptChunks(text);
        if (chunks.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> metadata = new HashMap<>();
        getWorkflowIdFromTask(task).ifPresent(workflowId -> metadata.put("workflow_id", workflowId));
        Loggers.CONTROLLER.info("Recovered {} interaction chunk(s) from workflow GraphInterrupt", chunks.size());
        return Optional.of(new TaskExecutionResult(TaskStatus.INPUT_REQUIRED, chunks, null, metadata));
    }

    private List<Object> parseInteractionInterruptChunks(String text) {
        Matcher matcher = INTERACTION_INTERRUPT_PATTERN.matcher(text);
        List<Object> chunks = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        while (matcher.find()) {
            int index = parseIndex(matcher.group(1));
            String id = matcher.group(2);
            Object value = parseInteractionValue(matcher.group(3));
            String key = index + "\u0000" + id + "\u0000" + value;
            if (seen.add(key)) {
                chunks.add(new OutputSchema(INTERACTION, index, new InteractionOutput(id, value)));
            }
        }
        return chunks;
    }

    private static int parseIndex(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static Object parseInteractionValue(String value) {
        if (value == null || "null".equals(value)) {
            return null;
        }
        return value;
    }

    private static String throwableText(Throwable throwable) {
        StringBuilder builder = new StringBuilder();
        Throwable current = throwable;
        Set<Throwable> seen = new java.util.HashSet<>();
        while (current != null && seen.add(current)) {
            builder.append(current).append('\n');
            if (current.getMessage() != null) {
                builder.append(current.getMessage()).append('\n');
            }
            current = current.getCause();
        }
        return builder.toString();
    }

    private void postTaskCompletion(Task task, TaskExecutionResult result,
                                    AgentSessionApi session, ModelContext context) {
        if (result.metadata != null && result.metadata.get("tool_message") instanceof ToolMessage toolMessage) {
            context.addMessages(toolMessage);
            Loggers.CONTROLLER.info("Added tool_message for completed task: {}", task.getTaskId());
        }

        if (result.output != null && !result.output.isEmpty()) {
            Object firstOutput = result.output.get(0);
            if (firstOutput instanceof OutputSchema os
                    && !(result.metadata != null && result.metadata.get("tool_message") instanceof ToolMessage)) {
                String type = os.getType();
                if ("plugin_final".equals(type) || "workflow_final".equals(type)) {
                    // Add tool result to context
                    String content = renderOutputPayloadContent(os.getPayload());
                    ToolMessage toolMsg = new ToolMessage(content, task.getTaskId());
                    context.addMessages(toolMsg);
                    Loggers.CONTROLLER.info("Added tool_message for completed task: {}", task.getTaskId());
                }
            }
        }

        // Clear interrupted state
        String workflowId = result.metadata != null ? (String) result.metadata.get("workflow_id") : null;
        if (workflowId != null) {
            clearInterruptedState(task, session, workflowId);
        }
    }

    private static String renderOutputPayloadContent(Object payload) {
        if (payload instanceof Map<?, ?> map && map.containsKey("output")) {
            return renderOutputPayloadValue(map.get("output"));
        }
        return renderOutputPayloadValue(payload);
    }

    private static String renderOutputPayloadValue(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof List<?> list && containsContentPart(list)) {
            return ContextUtils.extractTextContent(list);
        }
        if (value instanceof Map<?, ?> map && isRenderableContentMap(map)) {
            return ContextUtils.extractTextContent(map);
        }
        return String.valueOf(value);
    }

    private static boolean containsContentPart(List<?> list) {
        for (Object item : list) {
            if (item instanceof Map<?, ?> map && isRenderableContentMap(map)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRenderableContentMap(Map<?, ?> map) {
        return ContextUtils.isContentBlockMap(map);
    }

    // ==================== LLM Plan Generation ====================

    private LlmPlanResult generatePlanFromLlm(Event event, AgentSessionApi session,
                                               ModelContext context) {
        List<ToolInfo> tools = new ArrayList<>();
        if (abilityManager != null) {
            try {
                var method = abilityManager.getClass().getMethod("listToolInfo");
                @SuppressWarnings("unchecked")
                List<ToolInfo> toolInfos = (List<ToolInfo>) method.invoke(abilityManager);
                tools = toolInfos;
            } catch (Exception e) {
                Loggers.CONTROLLER.warning("Failed to get tool infos: {}", e.getMessage());
            }
        }
        Loggers.CONTROLLER.info("Loaded {} Tool(s) for generating plans", tools.size());

        // Build system messages from prompt template
        List<BaseMessage> systemMessages = new ArrayList<>();
        if (agentConfig.getPromptTemplate() != null) {
            for (Map<String, Object> msg : agentConfig.getPromptTemplate()) {
                if ("system".equals(String.valueOf(msg.get("role")))) {
                    Object content = msg.get("content");
                    systemMessages.add(new SystemMessage(content == null ? "" : String.valueOf(content)));
                }
            }
        }

        // Get memory keywords if enabled
        Map<String, String> keywords = getSystemPromptKeywords(event, session);
        // Apply keywords to system prompt
        if (!keywords.isEmpty() && !systemMessages.isEmpty()) {
            BaseMessage lastSystem = systemMessages.get(systemMessages.size() - 1);
            StringBuilder extra = new StringBuilder();
            for (Map.Entry<String, String> entry : keywords.entrySet()) {
                extra.append("\n").append(entry.getKey()).append(": ").append(entry.getValue());
            }
            lastSystem.setContent(lastSystem.getContentAsString() + extra.toString());
        }

        try {
            Model model = getModel();
            var contextWindow = context.getContextWindow(
                    systemMessages,
                    tools.isEmpty() ? null : tools,
                    null,
                    null,
                    Map.<String, Object>of("model", model)
            ).toCompletableFuture().join();
            var modelInfo = agentConfig.getModel().getModelInfo();
            ModelInvokeOptions options = ModelInvokeOptions.builder()
                    .model(modelInfo.getModelName())
                    .tools(contextWindow.getTools())
                    .temperature((float) modelInfo.getTemperature())
                    .topP((float) modelInfo.getTopP())
                    .timeout(ModelTimeoutResolver.resolvePerCallIdleTimeout(null, model.getModelClientConfig()))
                    .extraFields(new LinkedHashMap<>(modelInfo.getExtraFields()))
                    .build();
            AssistantMessage llmOutput = model.invoke(contextWindow.getMessages(), options)
                    .toCompletableFuture()
                    .join();

            // Parse tool calls into tasks
            List<Task> tasks = parseLlmOutputToTasks(llmOutput, session);

            // Add LLM output to context
            context.addMessages(copyAssistantMessage(llmOutput));

            return new LlmPlanResult(tasks, llmOutput);
        } catch (Exception e) {
            Loggers.CONTROLLER.error("Failed to invoke model: {}", e.getMessage());
            if (e instanceof BaseError be) {
                throw be;
            }
            throw ErrorHelper.buildError(StatusCode.AGENT_CONTROLLER_RUNTIME_ERROR,
                    "error_msg", e.getMessage());
        }
    }

    private List<Task> parseLlmOutputToTasks(AssistantMessage llmOutput, AgentSessionApi session) {
        List<Task> tasks = new ArrayList<>();
        if (llmOutput.getToolCalls() == null || llmOutput.getToolCalls().isEmpty()) {
            return tasks;
        }

        for (ToolCall toolCall : llmOutput.getToolCalls()) {
            String targetName = toolCall.getName();
            String taskType = resolveTaskType(targetName);
            String targetId = resolveTargetId(targetName);

            Task task = new Task(session.getSessionId(), toolCall.getId(), taskType);
            task.setDescription(targetName);
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("target_id", targetId);
            metadata.put("target_name", targetName);
            metadata.put("arguments", parseToolArguments(toolCall.getArguments()));
            task.setMetadata(metadata);
            tasks.add(task);
        }
        return tasks;
    }

    private Model getModel() {
        if (agentConfig.getModel() == null || agentConfig.getModel().getModelInfo() == null) {
            throw new IllegalStateException("Model configuration is required");
        }

        var modelInfo = agentConfig.getModel().getModelInfo();
        ModelClientConfig clientConfig = ModelClientConfig.builder()
                .clientProvider(agentConfig.getModel().getModelProvider())
                .apiKey(modelInfo.getApiKey())
                .apiBase(modelInfo.getApiBase())
                .timeout(modelInfo.getTimeout())
                .customHeaders(modelInfo.getCustomHeaders())
                .build();

        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                .modelName(modelInfo.getModelName())
                .temperature(modelInfo.getTemperature())
                .topP(modelInfo.getTopP())
                .extraFields(modelInfo.getExtraFields() != null
                        ? new java.util.LinkedHashMap<>(modelInfo.getExtraFields())
                        : new java.util.LinkedHashMap<>())
                .build();

        return new Model(clientConfig, requestConfig);
    }

    // ==================== Resumption Helpers ====================

    @SuppressWarnings("unchecked")
    private Optional<ResumeResult> findInterruptedTaskByNodeId(InteractiveInput interactiveInput,
                                                     AgentSessionApi session) {
        Map<String, Object> state = (Map<String, Object>) session.getState(STATE_KEY);
        if (state == null) {
            return Optional.empty();
        }

        Map<String, Object> interruptedTasks = (Map<String, Object>) state.get("interrupted_tasks");
        if (interruptedTasks == null || interruptedTasks.isEmpty()) {
            return Optional.empty();
        }

        List<String> nodeIds = new ArrayList<>(interactiveInput.getUserInputs().keySet());
        if (nodeIds.isEmpty()) {
            return Optional.empty();
        }

        Loggers.CONTROLLER.info("Looking for interrupted task with node_ids={}", nodeIds);

        for (Map.Entry<String, Object> entry : interruptedTasks.entrySet()) {
            Map<String, Object> taskInfo = (Map<String, Object>) entry.getValue();
            List<String> componentIds = (List<String>) taskInfo.get("component_ids");
            if (componentIds == null) {
                componentIds = List.of();
            }

            boolean matched = nodeIds.stream().anyMatch(componentIds::contains);
            if (matched) {
                Loggers.CONTROLLER.info("Found matching interrupted task: key={}", entry.getKey());

                Map<String, Object> aiMessageData = (Map<String, Object>) taskInfo.get("ai_message");
                AssistantMessage aiMessage = reconstructAssistantMessage(aiMessageData);
                List<Task> remainingTasks = deserializeTaskList(
                        (List<Map<String, Object>>) taskInfo.get("remaining_tasks"));
                Integer savedIteration = readIteration(taskInfo.get("iteration"));

                return Optional.of(new ResumeResult(aiMessage, remainingTasks, savedIteration, componentIds));
            }
        }
        return Optional.empty();
    }

    @SuppressWarnings("unchecked")
    private Optional<ResumeResult> findInterruptedTask(Task workflowTask, AgentSessionApi session) {
        Map<String, Object> state = (Map<String, Object>) session.getState(STATE_KEY);
        if (state == null) {
            return Optional.empty();
        }

        Map<String, Object> interruptedTasks = (Map<String, Object>) state.get("interrupted_tasks");
        if (interruptedTasks == null) {
            return Optional.empty();
        }

        Optional<String> workflowId = getWorkflowIdFromSchema(workflowTask.getDescription());
        if (workflowId.isEmpty()) {
            return Optional.empty();
        }

        String stateKey = workflowId.get().replace('.', '_');
        Map<String, Object> taskInfo = (Map<String, Object>) interruptedTasks.get(stateKey);
        if (taskInfo == null) {
            return Optional.empty();
        }

        Loggers.CONTROLLER.info("Found interrupted task for {} (key: {})", workflowTask.getDescription(), stateKey);
        Map<String, Object> aiMessageData = (Map<String, Object>) taskInfo.get("ai_message");
        AssistantMessage aiMessage = reconstructAssistantMessage(aiMessageData);
        List<Task> remainingTasks = deserializeTaskList(
                (List<Map<String, Object>>) taskInfo.get("remaining_tasks"));
        Integer savedIteration = readIteration(taskInfo.get("iteration"));
        List<String> componentIds = (List<String>) taskInfo.getOrDefault("component_ids", List.of());

        return Optional.of(new ResumeResult(aiMessage, remainingTasks, savedIteration, componentIds));
    }

    private static Integer readIteration(Object raw) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        return null;
    }

    // ==================== Stream Helpers ====================

    private Map<String, Object> sendFinalStream(String content, AgentSessionApi session) {
        writeLlmOutputChunks(content, session);
        Map<String, Object> payload = new HashMap<>();
        payload.put("output", content);
        payload.put("result_type", "answer");
        OutputSchema finalStream = new OutputSchema("answer", 0, payload);
        session.writeStream(finalStream);
        return payload;
    }

    private void writeLlmOutputChunks(String content, AgentSessionApi session) {
        if (content == null || content.isEmpty()) {
            return;
        }
        int index = 0;
        int offset = 0;
        while (offset < content.length()) {
            int codePoint = content.codePointAt(offset);
            String chunk = new String(Character.toChars(codePoint));
            Map<String, Object> payload = new HashMap<>();
            payload.put("output", chunk);
            payload.put("result_type", "answer");
            session.writeStream(new OutputSchema(LLM_OUTPUT, index++, payload));
            offset += Character.charCount(codePoint);
        }
    }

    private void sendErrorStream(String errorMsg, AgentSessionApi session) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("error", true);
        payload.put("message", errorMsg);
        payload.put("status", "failed");
        OutputSchema errorStream = new OutputSchema("final", 0, payload);
        session.writeStream(errorStream);
    }

    private void writeMessageStreamData(List<Object> streamData, AgentSessionApi session) {
        if (streamData == null) {
            return;
        }
        for (Object item : streamData) {
            session.writeStream(item);
        }
    }

    // ==================== Utility Methods ====================

    private String getDisplayContent(Event event) {
        Map<String, Object> inputMap = extractInputMap(event);
        if (!inputMap.isEmpty()) {
            Object query = inputMap.get("query");
            if (query instanceof InteractiveInput interactiveInput) {
                Object rawInputs = interactiveInput.getRawInputs();
                if (rawInputs != null) {
                    return String.valueOf(rawInputs);
                }
                Map<String, Object> userInputs = interactiveInput.getUserInputs();
                if (userInputs != null && !userInputs.isEmpty()) {
                    return String.valueOf(userInputs.values().iterator().next());
                }
                return "";
            }
            String queryText = ContextUtils.extractStructuredText(query);
            if (!queryText.isEmpty()) {
                return queryText;
            }
            String contentText = ContextUtils.extractStructuredText(inputMap.get("content"));
            if (!contentText.isEmpty()) {
                return contentText;
            }
            if (query instanceof String || inputMap.get("content") instanceof String) {
                return "";
            }
            Object structured = query != null ? query : inputMap.get("content");
            if (structured != null) {
                return ContextUtils.extractTextOrFallback(structured);
            }
        }
        if (event == null) {
            return "";
        }
        if (event instanceof InputEvent ie) {
            var inputData = ie.getInputData();
            if (inputData != null && !inputData.isEmpty()) {
                Object primaryInput = extractPrimaryInput(ie);
                return primaryInput != null ? primaryInput.toString() : "";
            }
        }
        return "";
    }

    /**
     * 这里不改成 Optional，因为兼容性回归测试会通过反射直接校验该私有方法返回 InteractiveInput 实例本身。
     */
    private InteractiveInput extractInteractiveInput(Event event) {
        Map<String, Object> inputMap = extractInputMap(event);
        Object directInteractiveInput = inputMap.get("interactive_input");
        if (directInteractiveInput instanceof InteractiveInput ii) {
            return ii;
        }
        Object query = inputMap.get("query");
        if (query instanceof InteractiveInput ii) {
            return ii;
        }
        if (event != null && event.getMetadata() != null) {
            Object input = event.getMetadata().get("interactive_input");
            if (input instanceof InteractiveInput ii) {
                return ii;
            }
        }
        return null;
    }

    private String resolveTaskType(String targetName) {
        // Check if target matches a workflow name
        if (resolveWorkflowIdByName(targetName).isPresent()) {
            return "workflow";
        }
        return "plugin";
    }

    private String resolveTargetId(String targetName) {
        Optional<String> workflowId = resolveWorkflowIdByName(targetName);
        if (workflowId.isPresent()) {
            return workflowId.get();
        }
        return findPluginIdByName(targetName).orElse(null);
    }

    private Optional<String> getWorkflowIdFromTask(Task task) {
        if (task.getMetadata() != null) {
            Object targetId = task.getMetadata().get("target_id");
            if (targetId instanceof String s && !s.isEmpty()) {
                return Optional.of(s);
            }
        }
        // Fallback: construct from schema
        String targetName = task.getDescription();
        return getWorkflowIdFromSchema(targetName);
    }

    private Optional<String> getWorkflowIdFromSchema(String workflowName) {
        for (WorkflowSchema ws : workflowSchemas()) {
            if (ws.getName().equals(workflowName)) {
                return Optional.of(ws.getId() + "_" + ws.getVersion());
            }
        }
        Optional<WorkflowCard> card = workflowCardFromAbilityManager(workflowName);
        if (card.isPresent()) {
            return Optional.of(workflowResourceId(card.get()));
        }
        return Optional.empty();
    }

    private Optional<String> resolveWorkflowIdByName(String workflowName) {
        return getWorkflowIdFromSchema(workflowName);
    }

    private Optional<WorkflowCard> workflowCardFromAbilityManager(String workflowName) {
        if (!(abilityManager instanceof AbilityManager manager) || workflowName == null) {
            return Optional.empty();
        }
        return manager.get(workflowName)
                .filter(WorkflowCard.class::isInstance)
                .map(WorkflowCard.class::cast);
    }

    private static String workflowResourceId(WorkflowCard card) {
        return card.getId() + "_" + card.getVersion();
    }

    private static void putTaskMetadata(Task task, String key, Object value) {
        Map<String, Object> metadata = task.getMetadata();
        if (metadata == null) {
            metadata = new HashMap<>();
            task.setMetadata(metadata);
        }
        metadata.put(key, value);
    }

    private static void logToolMessageError(String toolName, ToolMessage toolMessage) {
        if (toolMessage == null || toolMessage.getContent() == null) {
            return;
        }
        String content = ContextUtils.extractTextOrFallback(toolMessage.getContent());
        String normalized = content.toLowerCase(java.util.Locale.ROOT);
        if (normalized.contains("ability execution error") || normalized.contains("tool execution error")) {
            Loggers.CONTROLLER.error("tool execution error for {}: {}", toolName, content);
        }
    }

    private String ensureWorkflowId(Task task) {
        return getWorkflowIdFromTask(task).orElse("unknown");
    }

    private Optional<String> findPluginIdByName(String toolName) {
        for (PluginSchema ps : pluginSchemas()) {
            if (toolName.equals(ps.getName())) {
                return Optional.of(ps.getId());
            }
        }
        return Optional.empty();
    }

    private Optional<Task> resolveWorkflowFromTasks(List<Task> tasks) {
        for (Task task : tasks) {
            if ("workflow".equals(task.getTaskType())) {
                return Optional.of(task);
            }
        }
        return Optional.empty();
    }

    private boolean isWorkflowInterrupted(Object result) {
        if (result instanceof WorkflowOutput wo) {
            return wo.getState() == WorkflowExecutionState.INPUT_REQUIRED;
        }
        return false;
    }

    private List<Object> prepareWorkflowStreamData(Object result) {
        if (result instanceof WorkflowOutput wo && isWorkflowInterrupted(result)) {
            Object res = wo.getResult();
            if (res instanceof List<?> list) {
                return new ArrayList<>(list);
            }
        }
        Map<String, Object> payload = new HashMap<>();
        payload.put("output", result);
        payload.put("result_type", "answer");
        return List.of(new OutputSchema("workflow_final", 0, payload));
    }

    private void clearInterruptedState(Task task, AgentSessionApi session, String workflowId) {
        @SuppressWarnings("unchecked")
        Map<String, Object> state = (Map<String, Object>) session.getState(STATE_KEY);
        if (state == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> interruptedTasks = (Map<String, Object>) state.get("interrupted_tasks");
        if (interruptedTasks == null) {
            return;
        }
        String stateKey = workflowId.replace('.', '_');
        if (interruptedTasks.remove(stateKey) != null) {
            replaceControllerState(session, state);
            Loggers.CONTROLLER.info("Cleared interrupted state for workflow: {}", workflowId);
        }
    }

    private void replaceControllerState(AgentSessionApi session, Map<String, Object> state) {
        Map<String, Object> clearState = new HashMap<>();
        clearState.put(STATE_KEY, null);
        session.updateState(clearState);

        Map<String, Object> updatedState = new HashMap<>();
        updatedState.put(STATE_KEY, state);
        session.updateState(updatedState);
    }

    private List<String> extractComponentIdsFromInteractionData(List<Object> interactionData) {
        List<String> componentIds = new ArrayList<>();
        if (interactionData == null || interactionData.isEmpty()) {
            componentIds.add("questioner");
            return componentIds;
        }

        for (Object item : interactionData) {
            if (item instanceof OutputSchema os && INTERACTION.equals(os.getType())) {
                Object payload = os.getPayload();
                if (payload != null) {
                    try {
                        var method = payload.getClass().getMethod("getId");
                        Object id = method.invoke(payload);
                        if (id instanceof String s) {
                            componentIds.add(s);
                        }
                    } catch (Exception e) {
                        Loggers.CONTROLLER.warning("Failed to extract component_id: {}", e.getMessage());
                    }
                }
            }
        }

        if (componentIds.isEmpty()) {
            componentIds.add("questioner");
        }
        return componentIds;
    }

    private List<Object> getFirstInterrupt(List<Object> interactionData) {
        if (interactionData == null || interactionData.isEmpty()) {
            return List.of();
        }

        boolean firstFound = false;
        List<Object> result = new ArrayList<>();
        for (Object chunk : interactionData) {
            if (chunk instanceof OutputSchema os && INTERACTION.equals(os.getType())) {
                if (!firstFound) {
                    result.add(chunk);
                    firstFound = true;
                }
                // Skip additional interrupts
            } else {
                result.add(chunk);
            }
        }
        return result;
    }

    private int countInteractions(List<Object> interactionData) {
        if (interactionData == null) {
            return 0;
        }
        int count = 0;
        for (Object chunk : interactionData) {
            if (chunk instanceof OutputSchema os && INTERACTION.equals(os.getType())) {
                count++;
            }
        }
        return count;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> unwrapResult(Object result) {
        if (result instanceof List<?> list) {
            if (list.isEmpty()) {
                Map<String, Object> empty = new HashMap<>();
                empty.put("output", "");
                empty.put("result_type", "answer");
                return empty;
            }
            Object first = list.get(0);
            if (first instanceof OutputSchema os) {
                if (INTERACTION.equals(os.getType())) {
                    Map<String, Object> r = new HashMap<>();
                    r.put("interaction", list);
                    return r;
                }
                if (list.size() == 1 && os.getPayload() instanceof Map<?, ?> payload) {
                    return new HashMap<>((Map<String, Object>) payload);
                }
            }
            Map<String, Object> r = new HashMap<>();
            r.put("output", result);
            r.put("result_type", "answer");
            return r;
        }

        if (result instanceof OutputSchema os) {
            if (INTERACTION.equals(os.getType())) {
                Map<String, Object> r = new HashMap<>();
                r.put("interaction", List.of(os));
                return r;
            }
            if (os.getPayload() instanceof Map<?, ?> payload) {
                return new HashMap<>((Map<String, Object>) payload);
            }
            Map<String, Object> r = new HashMap<>();
            r.put("output", os.getPayload());
            r.put("result_type", "answer");
            return r;
        }

        if (result instanceof Map<?, ?> map) {
            return new HashMap<>((Map<String, Object>) map);
        }

        Map<String, Object> r = new HashMap<>();
        r.put("output", result);
        r.put("result_type", "answer");
        return r;
    }

    private Map<String, String> getSystemPromptKeywords(Event event, AgentSessionApi session) {
        Map<String, String> result = new HashMap<>();
        if (!enableMemory) {
            return result;
        }

        Map<String, Object> inputMap = extractInputMap(event);
        String userId = firstNonBlank(inputMap.get("user_id"), inputMap.get("userId"));
        if (userId.isBlank()) {
            return result;
        }

        String scopeId = agentConfig.getMemoryScopeId();
        String query = getDisplayContent(event);
        if (query.isBlank()) {
            query = stringValue(inputMap.get("query"));
        }

        if (enableMemVariables) {
            loadMemoryVariables(userId, scopeId, result);
        }
        if (enableLongTermMem) {
            loadLongTermMemory(userId, scopeId, query, result);
        }
        return result;
    }

    private void loadMemoryVariables(String userId, String scopeId, Map<String, String> result) {
        try {
            Map<String, String> variables = memoryRuntime.getVariables(userId, scopeId);
            if (variables == null || variables.isEmpty()) {
                result.put("sys_memory_variables", "{}");
                return;
            }
            Set<String> allowed = new HashSet<>();
            for (Param param : agentConfig.getAgentMemoryConfig().getMemVariables()) {
                if (param != null && param.getName() != null) {
                    allowed.add(param.getName());
                }
            }
            Map<String, String> filtered = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : variables.entrySet()) {
                if (allowed.contains(entry.getKey())) {
                    filtered.put(entry.getKey(), entry.getValue());
                }
            }
            result.put("sys_memory_variables", toJson(filtered, "{}"));
        } catch (Exception e) {
            Loggers.CONTROLLER.warning("Memory variable retrieval failed: {}", e.getMessage());
            result.put("sys_memory_variables", "{}");
        }
    }

    private void loadLongTermMemory(String userId, String scopeId, String query, Map<String, String> result) {
        List<String> memoryContents = new ArrayList<>();
        try {
            if (enableFragmentMemory) {
                memoryContents.addAll(memoryRuntime.searchUserMemoryContents(query, 10, userId, scopeId));
            }
            if (enableSummaryMemory) {
                memoryContents.addAll(memoryRuntime.searchUserHistorySummaryContents(query, 5, userId, scopeId));
            }
            result.put("sys_long_term_memory", toJson(memoryContents, "[]"));
        } catch (Exception e) {
            Loggers.CONTROLLER.warning("Long-term memory retrieval failed: {}", e.getMessage());
            result.put("sys_long_term_memory", "[]");
        }
    }

    private static String firstNonBlank(Object first, Object second) {
        String firstValue = stringValue(first);
        return !firstValue.isBlank() ? firstValue : stringValue(second);
    }

    private static String stringValue(Object value) {
        return value != null ? String.valueOf(value) : "";
    }

    private static String toJson(Object value, String fallback) {
        try {
            return OBJECT_MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            return fallback;
        }
    }

    private Map<String, Object> buildInteractiveInputExtensions(InteractiveInput input) {
        Map<String, Object> extensions = new HashMap<>();
        extensions.put("interactive_input", input);
        return extensions;
    }

    private AssistantMessage reconstructAssistantMessage(Map<String, Object> data) {
        if (data == null) {
            return new AssistantMessage("");
        }
        AssistantMessage message = new AssistantMessage("");
        message.setContent(data.get("content"));
        if (data.get("name") != null) {
            message.setName(String.valueOf(data.get("name")));
        }
        if (data.get("metadata") instanceof Map<?, ?> metadataMap) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadataMap.forEach((key, value) -> metadata.put(String.valueOf(key), value));
            message.setMetadata(metadata);
        }
        OffloadMessages.restoreAssistantFields(message, data);
        return message;
    }

    private static AssistantMessage copyAssistantMessage(AssistantMessage source) {
        if (source == null) {
            return new AssistantMessage("");
        }
        AssistantMessage copy = AssistantMessage.builder()
                .role(source.getRole())
                .name(source.getName())
                .content(source.getContent())
                .toolCalls(source.getToolCalls())
                .reasoningContent(source.getReasoningContent())
                .usageMetadata(source.getUsageMetadata())
                .responseModel(source.getResponseModel())
                .finishReason(source.getFinishReason())
                .parserContent(source.getParserContent())
                .promptTokenIds(source.getPromptTokenIds())
                .completionTokenIds(source.getCompletionTokenIds())
                .logprobs(source.getLogprobs())
                .metadata(source.getMetadata() == null ? null : new LinkedHashMap<>(source.getMetadata()))
                .build();
        if (copy.getToolCalls() == null || copy.getToolCalls().isEmpty()) {
            List<Object> extracted = ContextUtils.extractToolCalls(source);
            if (!extracted.isEmpty()) {
                copy.setToolCallsRaw(extracted);
            }
        }
        return copy;
    }

    private List<Map<String, Object>> serializeTaskList(List<Task> tasks) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Task task : tasks) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("session_id", task.getSessionId());
            map.put("task_id", task.getTaskId());
            map.put("task_type", task.getTaskType());
            map.put("description", task.getDescription());
            map.put("status", task.getStatus() != null ? task.getStatus().getValue() : null);
            map.put("inputs", task.getInputs());
            map.put("metadata", task.getMetadata());
            map.put("extensions", task.getExtensions());
            result.add(map);
        }
        return result;
    }

    private List<Task> deserializeTaskList(List<Map<String, Object>> data) {
        List<Task> tasks = new ArrayList<>();
        if (data == null) {
            return tasks;
        }
        for (Map<String, Object> map : data) {
            String sessionId = (String) map.getOrDefault("session_id", "");
            String taskId = (String) map.getOrDefault("task_id", "");
            String taskType = (String) map.getOrDefault("task_type", "");
            Task task = new Task(sessionId, taskId, taskType);
            task.setDescription((String) map.get("description"));
            String statusStr = (String) map.get("status");
            if (statusStr != null) {
                task.setStatus(TaskStatus.fromValue(statusStr));
            }
            task.setInputs(Task.fromMap(map).getInputs());
            @SuppressWarnings("unchecked")
            Map<String, Object> metadata = (Map<String, Object>) map.get("metadata");
            task.setMetadata(metadata);
            @SuppressWarnings("unchecked")
            Map<String, Object> extensions = (Map<String, Object>) map.get("extensions");
            task.setExtensions(extensions);
            tasks.add(task);
        }
        return tasks;
    }

    private Map<String, Object> extractInputMap(Event event) {
        if (!(event instanceof InputEvent inputEvent)) {
            return Map.of();
        }
        Object primaryInput = extractPrimaryInput(inputEvent).orElse(null);
        if (primaryInput instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typedMap = (Map<String, Object>) map;
            return typedMap;
        }
        return Map.of();
    }

    private Optional<Object> extractPrimaryInput(InputEvent event) {
        if (event == null || event.getInputData() == null || event.getInputData().isEmpty()) {
            return Optional.empty();
        }
        DataFrame firstInput = event.getInputData().get(0);
        if (firstInput instanceof DataFrame.TextDataFrame textDataFrame) {
            return Optional.of(textDataFrame.text());
        }
        if (firstInput instanceof DataFrame.JsonDataFrame jsonDataFrame) {
            return Optional.of(jsonDataFrame.data());
        }
        return Optional.of(firstInput);
    }

    private void setTaskArguments(Task task, Object arguments) {
        if (task.getMetadata() == null) {
            task.setMetadata(new HashMap<>());
        }
        task.getMetadata().put("arguments", arguments);
    }

    private Object getTaskArguments(Task task) {
        if (task.getMetadata() != null && task.getMetadata().containsKey("arguments")) {
            Object arguments = task.getMetadata().get("arguments");
            if (arguments instanceof String rawArguments) {
                return parseToolArguments(rawArguments);
            }
            return arguments;
        }
        if (task.getInputs() == null || task.getInputs().isEmpty()) {
            return Map.of();
        }
        if (task.getInputs().size() == 1) {
            return task.getInputs().get(0);
        }
        return task.getInputs();
    }

    private Object parseToolArguments(String rawArguments) {
        if (rawArguments == null || rawArguments.isBlank()) {
            return Map.of();
        }
        try {
            return OBJECT_MAPPER.readValue(rawArguments, STRING_OBJECT_MAP_TYPE);
        } catch (Exception e) {
            Loggers.CONTROLLER.warning("Failed to parse tool arguments as json, keeping raw string: {}", e.getMessage());
            return rawArguments;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> castArguments(Object arguments) {
        if (arguments instanceof Map<?, ?> map) {
            return new HashMap<>((Map<String, Object>) map);
        }
        return Map.of();
    }

    private String serializeTaskArguments(Object arguments) {
        if (arguments == null) {
            return "{}";
        }
        if (arguments instanceof String rawArguments) {
            return rawArguments;
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(arguments);
        } catch (Exception e) {
            Loggers.CONTROLLER.warning("Failed to serialize task arguments, falling back to empty object: {}",
                    e.getMessage());
            return "{}";
        }
    }

    private InteractiveInput buildResumeInteractiveInput(String query, List<String> componentIds) {
        if (componentIds == null || componentIds.isEmpty()) {
            return new InteractiveInput(query);
        }
        InteractiveInput interactiveInput = new InteractiveInput();
        if (!"questioner".equals(componentIds.get(0))) {
            interactiveInput.update(componentIds.get(0), query);
            return interactiveInput;
        }
        for (String componentId : componentIds) {
            interactiveInput.update(componentId, query);
        }
        return interactiveInput;
    }

    /**
     * Align with Python {@code llm_controller}: {@code initial = saved + 1} (no clamp to max).
     * When {@code initial > max_iteration}, resume must return "Maximum iteration reached".
     */
    private int resumeStartIteration(Integer savedIteration) {
        if (savedIteration == null) {
            return 1;
        }
        return Math.max(1, savedIteration + 1);
    }

    private Map<String, Object> maxIterationExceededResult(int initialIteration, AgentSessionApi session) {
        int maxIteration = agentConfig.getConstrain().getMaxIteration();
        if (initialIteration <= maxIteration) {
            return null;
        }
        Loggers.CONTROLLER.warning(
                "Max iteration {} will be exceeded, stopping with final response",
                maxIteration
        );
        return unwrapResult(sendFinalStream("Maximum iteration reached", session));
    }

    private static InteractiveInput withWorkflowInputAliases(InteractiveInput input) {
        if (input == null || input.getRawInputs() != null || input.getUserInputs() == null
                || input.getUserInputs().isEmpty()) {
            return input;
        }
        Map<String, Object> expanded = new LinkedHashMap<>(input.getUserInputs());
        Map<String, InteractiveInput> nestedInputs = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : input.getUserInputs().entrySet()) {
            String nodeId = entry.getKey();
            int dot = nodeId == null ? -1 : nodeId.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < nodeId.length()) {
                expanded.putIfAbsent(nodeId.substring(dot + 1), entry.getValue());
            }
            int firstDot = nodeId == null ? -1 : nodeId.indexOf('.');
            if (firstDot >= 0 && firstDot + 1 < nodeId.length()) {
                String parentNodeId = nodeId.substring(0, firstDot);
                String nestedNodeId = nodeId.substring(firstDot + 1);
                nestedInputs.computeIfAbsent(parentNodeId, ignored -> new InteractiveInput())
                        .update(nestedNodeId, entry.getValue());
            }
        }
        for (Map.Entry<String, InteractiveInput> entry : nestedInputs.entrySet()) {
            expanded.putIfAbsent(entry.getKey(), entry.getValue());
        }
        if (expanded.size() == input.getUserInputs().size()) {
            return input;
        }
        InteractiveInput copy = new InteractiveInput();
        copy.setUserInputs(expanded);
        return copy;
    }

    private List<WorkflowSchema> workflowSchemas() {
        List<WorkflowSchema> result = new ArrayList<>();
        if (agentConfig.getWorkflows() == null) {
            return result;
        }
        for (Object raw : agentConfig.getWorkflows()) {
            WorkflowSchema schema = convertSchema(raw, WorkflowSchema.class);
            if (schema != null) {
                result.add(schema);
            }
        }
        return result;
    }

    private List<PluginSchema> pluginSchemas() {
        List<PluginSchema> result = new ArrayList<>();
        if (agentConfig.getPlugins() == null) {
            return result;
        }
        for (Object raw : agentConfig.getPlugins()) {
            PluginSchema schema = convertSchema(raw, PluginSchema.class);
            if (schema != null) {
                result.add(schema);
            }
        }
        return result;
    }

    private static <T> T convertSchema(Object raw, Class<T> schemaType) {
        if (schemaType.isInstance(raw)) {
            return schemaType.cast(raw);
        }
        if (schemaType == WorkflowSchema.class && raw instanceof WorkflowCard workflowCard) {
            @SuppressWarnings("unchecked")
            T schema = (T) WorkflowSchema.builder()
                    .id(workflowCard.getId())
                    .name(workflowCard.getName())
                    .description(workflowCard.getDescription())
                    .version(workflowCard.getVersion())
                    .inputs(workflowInputs(workflowCard))
                    .build();
            return schema;
        }
        if (raw instanceof Map<?, ?> map) {
            return OBJECT_MAPPER.convertValue(map, schemaType);
        }
        return null;
    }

    private static Map<String, Object> workflowInputs(WorkflowCard workflowCard) {
        Object inputParams = workflowCard.getInputParams();
        if (!(inputParams instanceof Map<?, ?> map)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private static List<Map<String, Object>> copyPromptTemplate(List<? extends Map<String, ?>> promptTemplate) {
        List<Map<String, Object>> copy = new ArrayList<>();
        if (promptTemplate == null) {
            return copy;
        }
        for (Map<String, ?> item : promptTemplate) {
            copy.add(item == null ? new LinkedHashMap<>() : new LinkedHashMap<>(item));
        }
        return copy;
    }

    // ==================== Inner Records ====================

    private record LlmPlanResult(List<Task> tasks, AssistantMessage llmOutput) {
    }

    private record TaskExecutionResult(TaskStatus status, List<Object> output, String errorMessage,
                                       Map<String, Object> metadata) {
    }

    private record ResumeResult(AssistantMessage aiMessage, List<Task> remainingTasks,
                                Integer savedIteration, List<String> componentIds) {
    }
}
