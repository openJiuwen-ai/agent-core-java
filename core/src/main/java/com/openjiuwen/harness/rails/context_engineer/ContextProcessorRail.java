/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.context_engineer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.openjiuwen.core.common.eventbus.EventBus;
import com.openjiuwen.core.common.eventbus.EventBusHolder;
import com.openjiuwen.core.common.eventbus.Subscription;
import com.openjiuwen.core.common.eventbus.events.ModelRemovedEvent;
import com.openjiuwen.core.common.eventbus.events.ModelUpdatedEvent;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.context.context.SessionMemoryConfig;
import com.openjiuwen.core.context.context.SessionMemoryManager;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.processor.compressor.CurrentRoundCompressorConfig;
import com.openjiuwen.core.context.processor.compressor.DialogueCompressorConfig;
import com.openjiuwen.core.context.processor.compressor.FullCompactProcessorConfig;
import com.openjiuwen.core.context.processor.compressor.MicroCompactProcessorConfig;
import com.openjiuwen.core.context.processor.compressor.RoundLevelCompressorConfig;
import com.openjiuwen.core.context.processor.offloader.MessageSummaryOffloaderConfig;
import com.openjiuwen.core.context.processor.offloader.ToolResultBudgetProcessorConfig;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Configures context-engine processors for a DeepAgent/ReAct agent.
 *
 * <p>Mirrors Python's {@code ContextProcessorRail} in
 * {@code openjiuwen/harness/rails/context_engineer/context_processor_rail.py}.</p>
 */
public class ContextProcessorRail extends AgentRail {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String DEFAULT_MODEL_KEY = "__default__";
    static final String STREAM_CHUNKS_EMITTED_KEY = "_stream_chunks_emitted";

    private final boolean preset;
    private final List<ContextEngine.ProcessorSpec> userProcessors = new ArrayList<>();
    private final boolean sessionMemoryEnabled;
    private SessionMemoryConfig sessionMemoryConfig;
    private SessionMemoryManager sessionMemoryManager;
    private List<ContextEngine.ProcessorSpec> allProcessors = new ArrayList<>();
    private SystemPromptBuilder systemPromptBuilder;
    private BaseAgent boundAgent;
    private Subscription modelUpdatedSubscription;
    private Subscription modelRemovedSubscription;
    private String lastInstalledModelKey;
    private boolean hasGuardAssembly;
    private com.openjiuwen.core.context.processor.guard.ToolResultGuardHook guardHook;
    private Function<String, Boolean> guardTrustedLookup;
    private int guardMaxScanLength;

    /**
     * Processor specs keyed by model id. Evicts after 60 minutes idle; max 100 entries.
     */
    private final LoadingCache<String, List<ContextEngine.ProcessorSpec>> specsCache =
            CacheBuilder.newBuilder()
                    .maximumSize(100)
                    .expireAfterAccess(60, TimeUnit.MINUTES)
                    .build(new CacheLoader<>() {
                        @Override
                        public List<ContextEngine.ProcessorSpec> load(String modelId) {
                            return loadSpecsForModel(modelId);
                        }
                    });

    public ContextProcessorRail() {
        this(null, true, null);
    }

    public ContextProcessorRail(List<ContextEngine.ProcessorSpec> processors) {
        this(processors, true, null);
    }

    public ContextProcessorRail(ContextEngine.ProcessorSpec processor) {
        this(processor == null ? null : List.of(processor), true, null);
    }

    public ContextProcessorRail(List<ContextEngine.ProcessorSpec> processors, boolean preset,
                                SessionMemoryConfig sessionMemory) {
        this.preset = preset;
        if (processors != null) {
            this.userProcessors.addAll(processors);
        }
        this.sessionMemoryEnabled = sessionMemory != null;
        this.sessionMemoryConfig = sessionMemory;
        if (this.sessionMemoryConfig != null) {
            this.sessionMemoryManager = new SessionMemoryManager(this.sessionMemoryConfig);
        }
        setPriority(85);
    }

    @Override
    public void init(BaseAgent agent) {
        this.boundAgent = agent;
        Object config = readReactConfig(agent).orElse(null);
        if (config == null) {
            return;
        }
        ModelRequestConfig modelConfig = readModelConfig(config);
        ModelClientConfig modelClientConfig = readModelClientConfig(config);
        if (sessionMemoryConfig != null) {
            bindSessionMemoryDefaults(modelConfig, modelClientConfig);
        }

        List<ContextEngine.ProcessorSpec> mergedProcessors = preset
                ? mergeProcessors(buildPresetProcessors(modelConfig, modelClientConfig), userProcessors,
                modelConfig, modelClientConfig)
                : mergeProcessors(List.of(), userProcessors, modelConfig, modelClientConfig);
        writeContextProcessors(config, mergedProcessors);
        allProcessors = new ArrayList<>(mergedProcessors);
        lastInstalledModelKey = hasGuardAssembly ? null : DEFAULT_MODEL_KEY;
        subscribeModelEvents();
    }

    /**
     * Sets the guard assembly objects injected into guard processor instances
     * at instantiation time. Call before {@link #init(BaseAgent)}.
     *
     * @param guardHook custom hook (chain head) or {@code null} for the standard hook
     * @param guardTrustedLookup name-to-declaration function or {@code null} for undeclared
     * @param guardMaxScanLength sanitizer scan limit in bytes; non-positive uses the default
     */
    public void setGuardAssembly(
            com.openjiuwen.core.context.processor.guard.ToolResultGuardHook guardHook,
            Function<String, Boolean> guardTrustedLookup, int guardMaxScanLength) {
        this.guardHook = guardHook;
        this.guardTrustedLookup = guardTrustedLookup;
        this.guardMaxScanLength = guardMaxScanLength;
        this.hasGuardAssembly = true;
    }

    @Override
    public void uninit(BaseAgent agent) {
        cancelModelEventSubscriptions();
        invalidateAllSpecsCache();
        if (sessionMemoryManager != null) {
            sessionMemoryManager.shutdown();
        }
        readReactConfig(agent).ifPresent(config -> writeContextProcessors(config, List.of()));
        if (systemPromptBuilder != null) {
            systemPromptBuilder.removeSection("offload");
        }
        allProcessors = new ArrayList<>();
        boundAgent = null;
    }

    @Override
    public void beforeInvoke(AgentCallbackContext context) {
        fixIncompleteToolContext(context);
    }

    @Override
    public void beforeModelCall(AgentCallbackContext context) {
        resetOverflowRecoveryGates(context);
        refreshTaskStateRuntime(context);
        maybeInjectOffloadSection(context);
        refreshProcessorsForDynamicModel(context);
    }

    /**
     * Clears overflow-recovery extras for the current model-call attempt.
     *
     * <ul>
     *   <li>{@code retryAttempt == 0}: new ReAct model step — clear the once-per-chain
     *       attempted gate so a later iteration can recover again.</li>
     *   <li>every attempt: clear the pending-retry signal so {@code ModelBackupRail}
     *       may switch models if a prior compress+retry still failed.</li>
     * </ul>
     *
     * @param context callback context; {@code null} is ignored
     */
    private static void resetOverflowRecoveryGates(AgentCallbackContext context) {
        if (context == null || context.getExtra() == null) {
            return;
        }
        if (context.getRetryAttempt() == 0) {
            context.getExtra().remove(AgentCallbackContext.EXTRA_MODEL_EXCEPTION_RECOVERY_ATTEMPTED);
        }
        context.getExtra().remove(AgentCallbackContext.EXTRA_CONTEXT_OVERFLOW_RECOVERY_PENDING_RETRY);
    }

    @Override
    public void afterModelCall(AgentCallbackContext context) {
        refreshTaskStateRuntime(context);
    }

    @Override
    public void afterToolCall(AgentCallbackContext context) {
        refreshTaskStateRuntime(context);
    }

    @Override
    public void onModelException(AgentCallbackContext context) {
        refreshTaskStateRuntime(context);
        fixIncompleteToolContext(context);
        tryRecoverFromContextOverflow(context);
    }

    /**
     * Compresses context once on provider context-overflow errors and requests a
     * model-call retry when compression changed the context.
     *
     * <p>Priority 85 runs before {@code ModelBackupRail} (default 50). On success this
     * sets {@link AgentCallbackContext#EXTRA_CONTEXT_OVERFLOW_RECOVERY_PENDING_RETRY}
     * so backup switching yields for this exception wave (compress first; backup only
     * if compress+retry still fails). Within one {@code Rails.run} chain, recovery is
     * gated by {@link AgentCallbackContext#EXTRA_MODEL_EXCEPTION_RECOVERY_ATTEMPTED},
     * cleared in {@link #beforeModelCall} when {@code retryAttempt == 0}.</p>
     *
     * @param context callback context carrying the model exception
     */
    private void tryRecoverFromContextOverflow(AgentCallbackContext context) {
        if (context == null || context.getException() == null) {
            return;
        }
        if (Boolean.TRUE.equals(context.getExtra().get(
                AgentCallbackContext.EXTRA_MODEL_EXCEPTION_RECOVERY_ATTEMPTED))) {
            return;
        }
        ContextEngine engine = resolveContextEngine();
        ModelContext modelContext = context.getContext();
        if (engine == null || modelContext == null) {
            return;
        }
        boolean streaming = Boolean.TRUE.equals(context.getExtra().get("_streaming"));
        int streamChunksEmitted = readStreamChunksEmitted(context);
        // recoverFromModelException swallows compress RuntimeExceptions and returns
        // false; do not let recovery failures replace the original model exception.
        boolean isRecovered = engine.recoverFromModelException(
                modelContext.contextId(),
                context.getSession(),
                context.getException(),
                streaming,
                streamChunksEmitted,
                null);
        if (!isRecovered) {
            return;
        }
        context.getExtra().put(AgentCallbackContext.EXTRA_MODEL_EXCEPTION_RECOVERY_ATTEMPTED, Boolean.TRUE);
        context.getExtra().put(AgentCallbackContext.EXTRA_CONTEXT_OVERFLOW_RECOVERY_PENDING_RETRY, Boolean.TRUE);
        context.requestRetry(0);
    }

    private static int readStreamChunksEmitted(AgentCallbackContext context) {
        Object value = context.getExtra().get(STREAM_CHUNKS_EMITTED_KEY);
        if (value instanceof Number number) {
            return number.intValue();
        }
        return 0;
    }

    public List<ContextEngine.ProcessorSpec> getAllProcessors() {
        return new ArrayList<>(allProcessors);
    }

    /**
     * Invalidates cached processor specs for a model id.
     *
     * @param modelId model id; null or blank clears the default cache entry
     * @since 0.1.15
     */
    public void invalidateSpecsCache(String modelId) {
        specsCache.invalidate(cacheKey(modelId));
        // Reset so the next beforeModelCall re-fetches specs rather than skipping
        // due to stale key equality.
        lastInstalledModelKey = null;
    }

    /**
     * Invalidates all cached processor specs.
     *
     * @since 0.1.15
     */
    public void invalidateAllSpecsCache() {
        specsCache.invalidateAll();
        lastInstalledModelKey = null;
    }

    private void refreshProcessorsForDynamicModel(AgentCallbackContext context) {
        String cacheKey = cacheKey(resolveActiveModelId(context));
        if (Objects.equals(cacheKey, lastInstalledModelKey)) {
            return;
        }
        List<ContextEngine.ProcessorSpec> specs = specsCache.getUnchecked(cacheKey);
        applyProcessorSpecs(specs);
        lastInstalledModelKey = cacheKey;
        // initContext() already created the ModelContext with the previous processor
        // specs. Rebuild instances from the new specs and swap them into the live
        // context so subsequent context-window construction uses the updated processors.
        reconfigureContextProcessors(context, specs);
    }

    /**
     * Rebuilds processor instances from the new specs and swaps them into the
     * live {@link ModelContext} carried by {@code context}.
     * <p>
     * {@code initContext()} runs before {@code beforeModelCall}, so the context was
     * created with the old processor specs. Rebuilding here keeps context-window
     * construction aligned with the dynamically selected model.
     *
     * @param context the callback context carrying the live ModelContext
     * @param specs the new processor specs to instantiate
     * @since 0.1.15
     */
    private void reconfigureContextProcessors(AgentCallbackContext context,
            List<ContextEngine.ProcessorSpec> specs) {
        if (context == null || !(context.getContext() instanceof SessionModelContext sessionContext)) {
            return;
        }
        ContextEngine engine = resolveContextEngine();
        if (engine == null) {
            return;
        }
        List<SessionModelContext.ContextProcessorPort> newInstances = engine.createProcessorInstances(specs);
        injectGuardAssembly(newInstances);
        sessionContext.reconfigureProcessors(newInstances);
    }

    /**
     * Injects the guard assembly objects into every guard processor instance
     * (the single injection point after createProcessorInstances).
     *
     * @param instances processor instances just created from the specs
     */
    private void injectGuardAssembly(List<SessionModelContext.ContextProcessorPort> instances) {
        if (!hasGuardAssembly || instances == null) {
            return;
        }
        for (SessionModelContext.ContextProcessorPort instance : instances) {
            if (!(instance instanceof com.openjiuwen.core.context.processor.guard.ToolResultGuardProcessor
                    guardProcessor)) {
                continue;
            }
            guardProcessor.setGuardHook(guardHook != null ? guardHook
                    : new com.openjiuwen.core.context.processor.guard.TrustedCardToolResultGuardHook());
            if (guardTrustedLookup != null) {
                guardProcessor.setTrustedLookup(guardTrustedLookup);
            }
        }
    }

    private ContextEngine resolveContextEngine() {
        if (boundAgent instanceof ReActAgent reactAgent) {
            return reactAgent.getContextEngine();
        }
        return null;
    }

    private List<ContextEngine.ProcessorSpec> loadSpecsForModel(String modelId) {
        Object config = boundAgent == null ? null : readReactConfig(boundAgent).orElse(null);
        ModelRequestConfig modelConfig = config == null ? null : readModelConfig(config);
        ModelClientConfig modelClientConfig = config == null ? null : readModelClientConfig(config);
        if (!DEFAULT_MODEL_KEY.equals(modelId)) {
            Model resolved = Runner.resourceMgr().resolveModel(modelId, modelClientConfig, modelConfig);
            if (resolved != null) {
                modelConfig = resolved.getModelConfig();
                modelClientConfig = resolved.getModelClientConfig();
            }
        }
        if (sessionMemoryConfig != null) {
            bindSessionMemoryDefaults(modelConfig, modelClientConfig);
        }
        if (preset) {
            return mergeProcessors(buildPresetProcessors(modelConfig, modelClientConfig), userProcessors,
                    modelConfig, modelClientConfig);
        }
        return mergeProcessors(List.of(), userProcessors, modelConfig, modelClientConfig);
    }

    private void applyProcessorSpecs(List<ContextEngine.ProcessorSpec> specs) {
        allProcessors = new ArrayList<>(specs);
        if (boundAgent == null) {
            return;
        }
        readReactConfig(boundAgent).ifPresent(config -> writeContextProcessors(config, specs));
    }

    private void subscribeModelEvents() {
        EventBus eventBus = EventBusHolder.getInstance();
        modelUpdatedSubscription = eventBus.subscribe(ModelUpdatedEvent.class,
                event -> invalidateSpecsCache(event.getModelId()));
        modelRemovedSubscription = eventBus.subscribe(ModelRemovedEvent.class,
                event -> invalidateSpecsCache(event.getModelId()));
    }

    private void cancelModelEventSubscriptions() {
        if (modelUpdatedSubscription != null) {
            modelUpdatedSubscription.cancel();
            modelUpdatedSubscription = null;
        }
        if (modelRemovedSubscription != null) {
            modelRemovedSubscription.cancel();
            modelRemovedSubscription = null;
        }
    }

    private static String cacheKey(String dynamicModelId) {
        if (dynamicModelId == null || dynamicModelId.isBlank()) {
            return DEFAULT_MODEL_KEY;
        }
        return dynamicModelId;
    }

    private static String resolveActiveModelId(AgentCallbackContext context) {
        if (context == null) {
            return null;
        }
        if (context.getDynamicModelId() != null && !context.getDynamicModelId().isBlank()) {
            return context.getDynamicModelId();
        }
        Object fromExtra = context.getExtra() == null ? null : context.getExtra().get("target_model_id");
        return fromExtra instanceof String text ? text : null;
    }

    public boolean isSessionMemoryEnabled() {
        return sessionMemoryEnabled;
    }

    public SessionMemoryConfig getSessionMemoryConfig() {
        return sessionMemoryConfig;
    }

    public SessionMemoryManager getSessionMemoryManager() {
        return sessionMemoryManager;
    }

    static List<ContextEngine.ProcessorSpec> mergeProcessors(
            List<ContextEngine.ProcessorSpec> base,
            List<ContextEngine.ProcessorSpec> overrides,
            ModelRequestConfig modelConfig,
            ModelClientConfig modelClientConfig) {
        Map<String, Object> overrideMap = new LinkedHashMap<>();
        for (ContextEngine.ProcessorSpec spec : overrides == null ? List.<ContextEngine.ProcessorSpec>of() : overrides) {
            overrideMap.put(spec.processorType(), spec.config());
        }
        Set<String> baseOverrideKeys = new LinkedHashSet<>();
        for (ContextEngine.ProcessorSpec spec : base == null ? List.<ContextEngine.ProcessorSpec>of() : base) {
            if (overrideMap.containsKey(spec.processorType())) {
                baseOverrideKeys.add(spec.processorType());
            }
        }

        List<ContextEngine.ProcessorSpec> result = new ArrayList<>();
        for (ContextEngine.ProcessorSpec baseSpec : base == null ? List.<ContextEngine.ProcessorSpec>of() : base) {
            if (overrideMap.containsKey(baseSpec.processorType())) {
                result.add(new ContextEngine.ProcessorSpec(
                        baseSpec.processorType(),
                        buildMergedConfig(baseSpec.processorType(), overrideMap.get(baseSpec.processorType()),
                                baseSpec.config(), modelConfig, modelClientConfig)));
            } else {
                assignModelDefaults(baseSpec.config(), modelConfig, modelClientConfig);
                result.add(baseSpec);
            }
        }
        for (ContextEngine.ProcessorSpec override : overrides == null ? List.<ContextEngine.ProcessorSpec>of() : overrides) {
            if (!baseOverrideKeys.contains(override.processorType())) {
                result.add(new ContextEngine.ProcessorSpec(
                        override.processorType(),
                        buildMergedConfig(override.processorType(), override.config(), null,
                                modelConfig, modelClientConfig)));
            }
        }
        return result;
    }

    private List<ContextEngine.ProcessorSpec> buildPresetProcessors(ModelRequestConfig modelConfig,
                                                                    ModelClientConfig modelClientConfig) {
        if (sessionMemoryEnabled) {
            FullCompactProcessorConfig fullCompact = new FullCompactProcessorConfig();
            fullCompact.setModel(modelConfig);
            fullCompact.setModelClient(modelClientConfig);
            return List.of(
                    new ContextEngine.ProcessorSpec("ToolResultBudgetProcessor",
                            new ToolResultBudgetProcessorConfig()),
                    new ContextEngine.ProcessorSpec("MicroCompactProcessor",
                            new MicroCompactProcessorConfig()),
                    new ContextEngine.ProcessorSpec("FullCompactProcessor", fullCompact)
            );
        }

        MessageSummaryOffloaderConfig offloader = new MessageSummaryOffloaderConfig();
        offloader.setLargeMessageThreshold(10000);
        offloader.setOffloadMessageType(List.of("tool"));
        offloader.setProtectedToolNames(List.of("read_file:*SKILL.md", "reload_original_context_messages"));
        offloader.setModel(modelConfig);
        offloader.setModelClient(modelClientConfig);

        DialogueCompressorConfig dialogue = new DialogueCompressorConfig();
        dialogue.setTokensThreshold(100000);
        dialogue.setMessagesToKeep(10);
        dialogue.setKeepLastRound(false);
        dialogue.setCompressionTargetTokens(1800);
        dialogue.setModel(modelConfig);
        dialogue.setModelClient(modelClientConfig);

        CurrentRoundCompressorConfig currentRound = new CurrentRoundCompressorConfig();
        currentRound.setTokensThreshold(100000);
        currentRound.setMessagesToKeep(3);
        currentRound.setModel(modelConfig);
        currentRound.setModelClient(modelClientConfig);

        RoundLevelCompressorConfig roundLevel = new RoundLevelCompressorConfig();
        roundLevel.setTriggerTotalTokens(230000);
        roundLevel.setTargetTotalTokens(160000);
        roundLevel.setKeepRecentMessages(6);
        roundLevel.setModel(modelConfig);
        roundLevel.setModelClient(modelClientConfig);

        return List.of(
                new ContextEngine.ProcessorSpec("MessageSummaryOffloader", offloader),
                new ContextEngine.ProcessorSpec("DialogueCompressor", dialogue),
                new ContextEngine.ProcessorSpec("CurrentRoundCompressor", currentRound),
                new ContextEngine.ProcessorSpec("RoundLevelCompressor", roundLevel)
        );
    }

    private static Object buildMergedConfig(String key, Object overrideConfig, Object baseConfig,
                                            ModelRequestConfig modelConfig, ModelClientConfig modelClientConfig) {
        Object mergedConfig;
        if (baseConfig != null) {
            if (overrideConfig instanceof Map<?, ?> rawMap) {
                mergedConfig = mergeConfigWithOverrides(baseConfig, rawMap);
            } else {
                mergedConfig = overrideConfig;
            }
        } else if (overrideConfig instanceof Map<?, ?>) {
            throw new IllegalArgumentException("Processor '" + key
                    + "' does not exist in preset and cannot create config from map.");
        } else {
            mergedConfig = overrideConfig;
        }
        assignModelDefaults(mergedConfig, modelConfig, modelClientConfig);
        return mergedConfig;
    }

    static Object mergeConfigWithOverrides(Object baseConfig, Map<?, ?> overrides) {
        if (overrides == null || overrides.isEmpty()) {
            return baseConfig;
        }
        Object copy = OBJECT_MAPPER.convertValue(baseConfig, baseConfig.getClass());
        Map<String, Object> normalized = new LinkedHashMap<>();
        overrides.forEach((key, value) -> normalized.put(String.valueOf(key), value));
        try {
            return OBJECT_MAPPER.updateValue(copy, normalized);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to merge processor config overrides", ex);
        }
    }

    private void bindSessionMemoryDefaults(ModelRequestConfig modelConfig, ModelClientConfig modelClientConfig) {
        if (sessionMemoryConfig.getModel() == null) {
            sessionMemoryConfig.setModel(modelConfig);
        }
        if (sessionMemoryConfig.getModelClient() == null) {
            sessionMemoryConfig.setModelClient(modelClientConfig);
        }
        sessionMemoryManager.bindModelDefaults(modelConfig, modelClientConfig);
    }

    private static void assignModelDefaults(Object config, ModelRequestConfig modelConfig,
                                            ModelClientConfig modelClientConfig) {
        if (config == null) {
            return;
        }
        assignIfNull(config, "getModel", "setModel", ModelRequestConfig.class, modelConfig);
        assignIfNull(config, "getModelClient", "setModelClient", ModelClientConfig.class, modelClientConfig);
    }

    private static void assignIfNull(Object target, String getterName, String setterName, Class<?> setterType,
                                     Object value) {
        if (value == null) {
            return;
        }
        try {
            Method getter = target.getClass().getMethod(getterName);
            if (getter.invoke(target) != null) {
                return;
            }
            Method setter = target.getClass().getMethod(setterName, setterType);
            setter.invoke(target, value);
        } catch (ReflectiveOperationException ignored) {
            // Some processor configs do not carry model defaults.
        }
    }

    public static void fixIncompleteToolContext(AgentCallbackContext context) {
        if (context == null) {
            return;
        }
        context.getExtra().put("incomplete_tool_context_checked", true);
        ModelContext modelContext = context.getContext();
        if (modelContext == null) {
            return;
        }
        List<BaseMessage> messages = modelContext.getMessages(null, true);
        if (messages == null || messages.isEmpty()) {
            return;
        }
        List<BaseMessage> popped = modelContext.popMessages(messages.size(), true);
        List<BaseMessage> repaired = repairToolContext(popped == null || popped.isEmpty() ? messages : popped);
        if (!repaired.isEmpty()) {
            modelContext.addMessages(repaired).toCompletableFuture().join();
        }
    }

    public static String ensureJsonArguments(Object value) {
        if (value instanceof Map<?, ?> map) {
            try {
                return pythonStyleJson(OBJECT_MAPPER.writeValueAsString(map));
            } catch (Exception ignored) {
                return "{}";
            }
        }
        if (!(value instanceof String text) || text.isBlank()) {
            return "{}";
        }
        try {
            Object parsed = OBJECT_MAPPER.readValue(text, Object.class);
            return parsed instanceof Map<?, ?> ? text : "{}";
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private static String pythonStyleJson(String compactJson) {
        return compactJson == null ? "{}" : compactJson.replace(":", ": ").replace(",", ", ");
    }

    private static List<BaseMessage> repairToolContext(List<BaseMessage> messages) {
        List<BaseMessage> repaired = new ArrayList<>();
        Map<String, ToolCall> pendingToolCalls = new LinkedHashMap<>();
        for (BaseMessage message : messages) {
            if (message instanceof ToolMessage toolMessage) {
                pendingToolCalls.remove(Objects.toString(toolMessage.getToolCallId(), ""));
                repaired.add(toolMessage);
                continue;
            }
            flushMissingToolMessages(repaired, pendingToolCalls);
            if (message instanceof AssistantMessage assistantMessage) {
                sanitizeToolCalls(assistantMessage);
                repaired.add(assistantMessage);
                if (assistantMessage.getToolCalls() != null) {
                    for (ToolCall toolCall : assistantMessage.getToolCalls()) {
                        pendingToolCalls.put(Objects.toString(toolCall.getId(), ""), toolCall);
                    }
                }
                continue;
            }
            repaired.add(message);
        }
        flushMissingToolMessages(repaired, pendingToolCalls);
        return repaired;
    }

    private static void sanitizeToolCalls(AssistantMessage assistantMessage) {
        if (assistantMessage.getToolCalls() == null) {
            return;
        }
        for (ToolCall toolCall : assistantMessage.getToolCalls()) {
            toolCall.setArguments(ensureJsonArguments(toolCall.getArguments()));
        }
    }

    private static void flushMissingToolMessages(List<BaseMessage> repaired, Map<String, ToolCall> pendingToolCalls) {
        for (String toolCallId : new ArrayList<>(pendingToolCalls.keySet())) {
            repaired.add(new ToolMessage("[Tool execution interrupted]", toolCallId));
        }
        pendingToolCalls.clear();
    }

    private static void refreshTaskStateRuntime(AgentCallbackContext context) {
        if (context == null) {
            return;
        }
        Object session = context.getSession();
        if (session == null) {
            return;
        }
        readSessionState(session).ifPresent(state -> {
            Object taskState = state.getOrDefault("task_state", state);
            context.getExtra().put("task_state", taskState);
            Object iteration = state.containsKey("iteration")
                    ? state.get("iteration")
                    : readNestedIteration(state.get("stop_condition_state"));
            if (iteration != null) {
                context.getExtra().put("iteration", iteration);
            }
            Map<String, Object> update = new LinkedHashMap<>(state);
            if (state.get("plan_mode") instanceof Map<?, ?> planModeRaw) {
                Map<String, Object> planMode = new LinkedHashMap<>();
                planModeRaw.forEach((key, value) -> planMode.put(String.valueOf(key), value));
                Object mode = planMode.getOrDefault("mode", "normal");
                planMode.putIfAbsent("pre_plan_mode", mode);
                update.put("plan_mode", planMode);
            }
            invokeUpdateState(session, update);
        });
    }

    private static Object readNestedIteration(Object stopConditionState) {
        if (stopConditionState instanceof Map<?, ?> map) {
            return map.get("iteration");
        }
        return null;
    }

    private static Optional<Map<String, Object>> readSessionState(Object session) {
        if (session instanceof AgentSessionApi sessionApi) {
            return asStringObjectMap(sessionApi.getState(null));
        }
        try {
            Method method = session.getClass().getMethod("getState");
            Object value = method.invoke(session);
            return asStringObjectMap(value);
        } catch (ReflectiveOperationException ignored) {
            try {
                Method method = session.getClass().getMethod("get_state");
                Object value = method.invoke(session);
                return asStringObjectMap(value);
            } catch (ReflectiveOperationException ignoredAgain) {
                return Optional.empty();
            }
        }
    }

    private static void invokeUpdateState(Object session, Map<String, Object> update) {
        if (session instanceof AgentSessionApi sessionApi) {
            sessionApi.updateState(update);
            return;
        }
        try {
            Method method = session.getClass().getMethod("updateState", Map.class);
            method.invoke(session, update);
            return;
        } catch (ReflectiveOperationException ignored) {
            // Fall through to Python-style snake_case.
        }
        try {
            Method method = session.getClass().getMethod("update_state", Map.class);
            method.invoke(session, update);
        } catch (ReflectiveOperationException ignored) {
            // Dynamic sessions may expose read-only state.
        }
    }

    private void maybeInjectOffloadSection(AgentCallbackContext context) {
        if (context != null && context.getExtra() != null) {
            Object builder = context.getExtra().get("system_prompt_builder");
            boolean shouldInject = builder instanceof SystemPromptBuilder && !allProcessors.isEmpty();
            if (builder instanceof SystemPromptBuilder systemPromptBuilder) {
                this.systemPromptBuilder = systemPromptBuilder;
                if (shouldInject) {
                    systemPromptBuilder.addSection(new PromptSection(
                            "offload",
                            Map.of(
                                    "cn", "上下文压缩提示: 如需查看已卸载内容, 调用 reload_original_context_messages。",
                                    "en", "Context Compression: call reload_original_context_messages for offloaded content."
                            ),
                            90
                    ));
                } else {
                    systemPromptBuilder.removeSection("offload");
                }
                context.getExtra().put("offload_section_enabled", shouldInject);
                return;
            }
            context.getExtra().put("offload_section_enabled", true);
        }
    }

    private static Optional<Map<String, Object>> asStringObjectMap(Object value) {
        if (!(value instanceof Map<?, ?> rawMap)) {
            return Optional.empty();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        rawMap.forEach((key, mapValue) -> result.put(String.valueOf(key), mapValue));
        return Optional.of(result);
    }

    private static Optional<Object> readReactConfig(BaseAgent agent) {
        if (agent == null) {
            return Optional.empty();
        }
        if (agent instanceof ReActAgent reactAgent) {
            return Optional.of(reactAgent.getConfig());
        }
        // DeepAgent wraps a ReActAgent in a "reactAgent" field; try that path first.
        Optional<Object> reactAgent = readField(agent, "react_agent").or(() -> readField(agent, "reactAgent"));
        if (reactAgent.isPresent()) {
            return reactAgent.flatMap(value -> readField(value, "_config").or(() -> readField(value, "config")));
        }
        // When init(BaseAgent) is called by BaseAgent.registerRail(), the agent
        // is a ReActAgent that carries its config directly (no wrapper field).
        // Fall back to reading "_config" / "config" on the agent itself.
        return readField(agent, "_config").or(() -> readField(agent, "config"));
    }

    private static Optional<Object> readField(Object target, String fieldName) {
        try {
            Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return Optional.ofNullable(field.get(target));
        } catch (ReflectiveOperationException ignored) {
            return Optional.empty();
        }
    }

    private static ModelRequestConfig readModelConfig(Object config) {
        if (config instanceof ReActAgentConfig reactConfig) {
            return reactConfig.getModelConfigObj();
        }
        return invokeGetter(config, "getModelConfigObj", ModelRequestConfig.class).orElse(null);
    }

    private static ModelClientConfig readModelClientConfig(Object config) {
        if (config instanceof ReActAgentConfig reactConfig) {
            return reactConfig.getModelClientConfig();
        }
        return invokeGetter(config, "getModelClientConfig", ModelClientConfig.class).orElse(null);
    }

    private static <T> Optional<T> invokeGetter(Object target, String methodName, Class<T> valueType) {
        try {
            Method method = target.getClass().getMethod(methodName);
            Object value = method.invoke(target);
            return valueType.isInstance(value) ? Optional.of(valueType.cast(value)) : Optional.empty();
        } catch (ReflectiveOperationException ignored) {
            return Optional.empty();
        }
    }

    private static void writeContextProcessors(Object config, List<ContextEngine.ProcessorSpec> processors) {
        if (config instanceof ReActAgentConfig reactConfig) {
            reactConfig.setContextProcessors(processors);
            return;
        }
        try {
            Method method = config.getClass().getMethod("setContextProcessors", List.class);
            method.invoke(config, processors);
        } catch (ReflectiveOperationException ignored) {
            try {
                Method method = config.getClass().getMethod("configureContextProcessors", List.class);
                method.invoke(config, processors);
            } catch (ReflectiveOperationException ignoredAgain) {
                // Dynamic test agents may not expose a JavaBean setter.
            }
        }
    }
}
