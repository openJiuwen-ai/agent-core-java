/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.context;

import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.context.context.ContextUtils;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.processor.compressor.CurrentRoundCompressor;
import com.openjiuwen.core.context.processor.compressor.DialogueCompressor;
import com.openjiuwen.core.context.processor.compressor.FullCompactProcessor;
import com.openjiuwen.core.context.processor.compressor.MicroCompactProcessor;
import com.openjiuwen.core.context.processor.compressor.MultimodalHistoryCompactor;
import com.openjiuwen.core.context.processor.compressor.RoundLevelCompressor;
import com.openjiuwen.core.context.processor.offloader.MessageOffloader;
import com.openjiuwen.core.context.processor.offloader.MessageSummaryOffloader;
import com.openjiuwen.core.context.processor.offloader.ToolResultBudgetProcessor;
import com.openjiuwen.core.context.schema.ContextEngineConfig;
import com.openjiuwen.core.context.token.SimpleTokenCounter;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages the lifecycle and processing of conversational context.
 *
 * <p>Mirrors Python's {@code ContextEngine} in
 * {@code openjiuwen/core/context_engine/context_engine.py}.</p>
 */
public class ContextEngine {
    public static final String DEFAULT_CONTEXT_ID = "default_context_id";
    public static final String DEFAULT_SESSION_ID = "default_session_id";

    private static final Map<String, ProcessorFactory> PROCESSOR_FACTORY_MAP = new ConcurrentHashMap<>();

    static {
        registerProcessor("DialogueCompressor", DialogueCompressor.class);
        registerProcessor("RoundLevelCompressor", RoundLevelCompressor.class);
        registerProcessor("CurrentRoundCompressor", CurrentRoundCompressor.class);
        registerProcessor("MicroCompactProcessor", MicroCompactProcessor.class);
        registerProcessor("MultimodalHistoryCompactor", MultimodalHistoryCompactor.class);
        registerProcessor("FullCompactProcessor", FullCompactProcessor.class);
        registerProcessor("MessageOffloader", MessageOffloader.class);
        registerProcessor("MessageSummaryOffloader", MessageSummaryOffloader.class);
        registerProcessor("ToolResultBudgetProcessor", ToolResultBudgetProcessor.class);
        registerProcessor("ToolResultGuardProcessor",
                com.openjiuwen.core.context.processor.guard.ToolResultGuardProcessor.class);
    }

    private final ContextEngineConfig config;
    private final SessionModelContext.WorkspacePort workspace;
    private final SessionModelContext.SysOperationPort sysOperation;
    private final SessionModelContext.ModelContextWindowTokenProvider modelContextWindowTokenProvider;
    private final Map<String, ModelContext> contextPool = new ConcurrentHashMap<>();
    private final Map<String, List<ProcessorSpec>> installedProcessorSpecs = new ConcurrentHashMap<>();

    public ContextEngine() {
        this(null);
    }

    public ContextEngine(ContextEngineConfig config) {
        this(config, null, null);
    }

    public ContextEngine(ContextEngineConfig config, SessionModelContext.WorkspacePort workspace,
                         SessionModelContext.SysOperationPort sysOperation) {
        this(config, workspace, sysOperation, ContextUtils::fetchOpenrouterModelContextWindowTokens);
    }

    public ContextEngine(ContextEngineConfig config, SessionModelContext.WorkspacePort workspace,
                         SessionModelContext.SysOperationPort sysOperation,
                         SessionModelContext.ModelContextWindowTokenProvider modelContextWindowTokenProvider) {
        this.config = config == null ? new ContextEngineConfig() : config;
        this.workspace = workspace;
        this.sysOperation = sysOperation;
        this.modelContextWindowTokenProvider = modelContextWindowTokenProvider == null
                ? ContextUtils::fetchOpenrouterModelContextWindowTokens
                : modelContextWindowTokenProvider;
    }

    public ModelContext createContext() {
        return createContext(DEFAULT_CONTEXT_ID, null);
    }

    public ModelContext createContext(String contextId, Object session) {
        return createContext(contextId, session, null, null, null);
    }

    public ModelContext createContext(String contextId, Object session, List<ProcessorSpec> processors,
                                      List<BaseMessage> historyMessages,
                                      ModelContext.TokenCounterPort tokenCounter) {
        String processedContextId = processContextId(contextId == null ? DEFAULT_CONTEXT_ID : contextId);
        String sessionId = resolveSessionId(session);
        String fullContextId = sessionId + "_" + processedContextId;
        ModelContext context = contextPool.computeIfAbsent(fullContextId, ignored -> newSessionContext(
                processedContextId, sessionId, session, processors, historyMessages, tokenCounter));
        if (context instanceof SessionModelContext sessionModelContext) {
            sessionModelContext.setSessionRef(session);
            installedProcessorSpecs.putIfAbsent(fullContextId, copyProcessorSpecs(processors));
            alignProcessorsOnCacheHit(sessionModelContext, fullContextId, processors);
        }
        loadStateFromSession(context, session, historyMessages);
        return context;
    }

    /**
     * Aligns cached context processors when a later {@link #createContext} call supplies a different
     * declaration (type and/or config), e.g. checkpointer seed without processors then agent init,
     * or the same types with updated processor configs.
     *
     * <p>{@code null} specs mean the caller did not request a processor update and existing
     * instances are left unchanged.</p>
     *
     * @param context cached session model context
     * @param fullContextId pool key for this context
     * @param processors requested processor declaration; {@code null} skips alignment
     */
    private void alignProcessorsOnCacheHit(SessionModelContext context, String fullContextId,
                                           List<ProcessorSpec> processors) {
        if (processors == null) {
            return;
        }
        List<ProcessorSpec> installed = installedProcessorSpecs.getOrDefault(fullContextId, List.of());
        if (hasSameProcessorDeclaration(installed, processors)) {
            return;
        }
        context.reconfigureProcessors(createProcessorInstances(processors));
        installedProcessorSpecs.put(fullContextId, copyProcessorSpecs(processors));
    }

    /**
     * Compares two processor declarations by ordered type and config equality.
     *
     * @param installed last installed declaration for the cached context
     * @param requested processor specs from the createContext call
     * @return {@code true} when sizes and each {@code (processorType, config)} pair match
     */
    private static boolean hasSameProcessorDeclaration(List<ProcessorSpec> installed,
                                                       List<ProcessorSpec> requested) {
        if (installed.size() != requested.size()) {
            return false;
        }
        for (int index = 0; index < installed.size(); index++) {
            ProcessorSpec left = installed.get(index);
            ProcessorSpec right = requested.get(index);
            if (!Objects.equals(left.processorType(), right.processorType())
                    || !Objects.equals(left.config(), right.config())) {
                return false;
            }
        }
        return true;
    }

    private static List<ProcessorSpec> copyProcessorSpecs(List<ProcessorSpec> processors) {
        if (processors == null || processors.isEmpty()) {
            return List.of();
        }
        return List.copyOf(processors);
    }

    private SessionModelContext newSessionContext(String processedContextId, String sessionId, Object session,
                                                  List<ProcessorSpec> processors, List<BaseMessage> historyMessages,
                                                  ModelContext.TokenCounterPort tokenCounter) {
        List<SessionModelContext.ContextProcessorPort> processorInstances = createProcessorInstances(processors);

        // Default to CJK-weighted SimpleTokenCounter when no encoder is configured.
        // when the caller omits token_counter. TiktokenCounter has no encoder in this JDK build.
        ModelContext.TokenCounterPort effectiveTokenCounter = tokenCounter != null
                ? tokenCounter
                : defaultTokenCounter();

        if (config.isEnableOpenrouterModelContextWindowTokens()) {
            modelContextWindowTokenProvider.fetch(config.getOpenrouterRequestTimeout());
        }

        return new SessionModelContext(
                processedContextId,
                sessionId,
                config,
                historyMessages == null ? List.of() : historyMessages,
                processorInstances,
                effectiveTokenCounter,
                session,
                workspace,
                sysOperation,
                modelContextWindowTokenProvider
        );
    }

    private static ModelContext.TokenCounterPort defaultTokenCounter() {
        SimpleTokenCounter counter = new SimpleTokenCounter();
        return messages -> counter.countMessages(messages == null ? List.of() : messages);
    }

    public ModelContext getContext() {
        return getContext(DEFAULT_CONTEXT_ID, DEFAULT_SESSION_ID);
    }

    public ModelContext getContext(String contextId) {
        return getContext(contextId, DEFAULT_SESSION_ID);
    }

    public ModelContext getContext(String contextId, String sessionId) {
        String processedContextId = processContextId(contextId == null ? DEFAULT_CONTEXT_ID : contextId);
        String effectiveSessionId = sessionId == null ? DEFAULT_SESSION_ID : sessionId;
        return contextPool.get(effectiveSessionId + "_" + processedContextId);
    }

    public Object compressContext(String contextId, Object session) {
        return compressContext(contextId, session, null, null, null);
    }

    public Object compressContext(String contextId, Object session, String sessionId, List<String> processorTypes,
                                  Map<String, Object> kwargs) {
        String resolvedSessionId = session != null ? resolveSessionId(session)
                : (sessionId == null ? DEFAULT_SESSION_ID : sessionId);
        String effectiveContextId = contextId == null ? DEFAULT_CONTEXT_ID : contextId;
        ModelContext context = getContext(effectiveContextId, resolvedSessionId);
        if (context == null) {
            throw ErrorHelper.buildError(StatusCode.CONTEXT_EXECUTION_ERROR,
                    "error_msg", "cannot find context '" + effectiveContextId + "' in session '"
                            + resolvedSessionId + "'");
        }
        if (!(context instanceof SessionModelContext sessionModelContext)) {
            throw ErrorHelper.buildError(StatusCode.CONTEXT_EXECUTION_ERROR,
                    "error_msg", "context '" + effectiveContextId + "' does not support active compression");
        }

        Map<String, Object> effectiveKwargs = new LinkedHashMap<>(kwargs == null ? Map.of() : kwargs);
        if (sysOperation != null) {
            effectiveKwargs.putIfAbsent("sys_operation", sysOperation);
        }
        return sessionModelContext.compressContext(processorTypes, effectiveKwargs).toCompletableFuture().join();
    }

    /**
     * Recovers from a model context-window rejection by compressing once.
     *
     * <p>A retry is warranted only when the provider error describes an input/context limit,
     * {@link #compressContext} returns {@code compressed}, and the context footprint
     * (message count + content size) strictly shrinks. A processor that emits an event
     * without reducing size must not trigger retry. Streaming responses that already
     * emitted chunks are not recovered (avoids duplicating output).</p>
     *
     * @param contextId context id; {@code null} uses the default
     * @param session session owning the context
     * @param exception model-call failure
     * @param streaming whether the failed call was streaming
     * @param streamChunksEmitted number of stream chunks already visible to the caller
     * @param kwargs optional compress kwargs; {@code compression_trigger} defaults to
     *               {@code model_context_overflow}
     * @return {@code true} when compression shrank the context and the caller should retry
     */
    public boolean recoverFromModelException(String contextId, Object session, Throwable exception,
                                             boolean streaming, int streamChunksEmitted,
                                             Map<String, Object> kwargs) {
        if (!config.isEnableModelContextOverflowRecovery()) {
            return false;
        }
        if (streaming && streamChunksEmitted > 0) {
            Loggers.CONTEXT_ENGINE.warning(
                    "skip model context recovery after streaming output was emitted, stream_chunks_emitted="
                            + streamChunksEmitted);
            return false;
        }
        if (!isContextOverflowError(exception, config.getExtraContextOverflowKeywords())) {
            return false;
        }

        Map<String, Object> compressionKwargs = new LinkedHashMap<>(kwargs == null ? Map.of() : kwargs);
        compressionKwargs.putIfAbsent("compression_trigger", "model_context_overflow");
        final String effectiveContextId = contextId == null ? DEFAULT_CONTEXT_ID : contextId;
        final String resolvedSessionId;
        final int beforeFootprint;
        final Object result;
        try {
            resolvedSessionId = session != null ? resolveSessionId(session) : DEFAULT_SESSION_ID;
            ModelContext modelContext = getContext(effectiveContextId, resolvedSessionId);
            beforeFootprint = estimateContextFootprint(
                    modelContext == null ? List.of() : modelContext.getMessages(null, true));
            result = compressContext(contextId, session, null, null, compressionKwargs);
        } catch (RuntimeException compressFailure) {
            // Intentional broad catch: recovery must never replace the original model
            // exception with a compress failure (BaseError and other runtime failures
            // included). Error/Throwable still propagate. Same pattern as createProcessor.
            Loggers.CONTEXT_ENGINE.warning(
                    "model context recovery compress failed; preserving original model exception: "
                            + compressFailure.getMessage());
            return false;
        }
        Object resultCode = result instanceof Map<?, ?> map ? map.get("result") : result;
        if (!SessionModelContext.ACTIVE_COMPRESSION_RESULT_COMPRESSED.equals(resultCode)) {
            Loggers.CONTEXT_ENGINE.info(
                    "model context recovery did not change context, result=" + resultCode);
            return false;
        }
        ModelContext afterContext = getContext(effectiveContextId, resolvedSessionId);
        int afterFootprint = estimateContextFootprint(
                afterContext == null ? List.of() : afterContext.getMessages(null, true));
        if (afterFootprint >= beforeFootprint) {
            Loggers.CONTEXT_ENGINE.info(
                    "model context recovery did not shrink context, before_footprint="
                            + beforeFootprint + ", after_footprint=" + afterFootprint);
            return false;
        }
        Loggers.CONTEXT_ENGINE.info("model context recovery compressed context");
        return true;
    }

    /**
     * Estimates recoverable context size for overflow recovery decisions.
     *
     * <p>Combines message count with total content length so a same-count rewrite that
     * does not shrink text (or grows it) is treated as ineffective compression.</p>
     *
     * @param messages context messages; {@code null} is treated as empty
     * @return non-negative footprint score
     */
    static int estimateContextFootprint(List<BaseMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int contentChars = 0;
        for (BaseMessage message : messages) {
            if (message == null) {
                continue;
            }
            String content = ContextUtils.extractTextContent(message.getContent());
            contentChars += content.length();
        }
        return messages.size() + contentChars;
    }

    /**
     * Returns whether {@code exception} describes an input context overflow.
     *
     * @param exception provider or wrapped model error
     * @return {@code true} when the error is treated as recoverable context overflow
     */
    public static boolean isContextOverflowError(Throwable exception) {
        return isContextOverflowError(exception, List.of());
    }

    /**
     * Returns whether {@code exception} describes an input context overflow,
     * including optional extra keyword phrases from configuration.
     *
     * @param exception provider or wrapped model error
     * @param extraKeywords additional phrases; may be {@code null} or empty
     * @return {@code true} when the error is treated as recoverable context overflow
     */
    public static boolean isContextOverflowError(Throwable exception, Collection<String> extraKeywords) {
        return ContextOverflowErrorMatcher.matches(exception, extraKeywords);
    }

    public void clearContext() {
        clearContext(null, null);
    }

    public void clearContext(String contextId, String sessionId) {
        if (sessionId == null) {
            contextPool.clear();
            installedProcessorSpecs.clear();
            return;
        }

        if (contextId == null) {
            contextPool.entrySet().removeIf(entry -> {
                if (sessionId.equals(entry.getValue().sessionId())) {
                    installedProcessorSpecs.remove(entry.getKey());
                    return true;
                }
                return false;
            });
            return;
        }

        String processedContextId = processContextId(contextId);
        String fullContextId = sessionId + "_" + processedContextId;
        contextPool.remove(fullContextId);
        installedProcessorSpecs.remove(fullContextId);
    }

    public Map<String, Object> saveContexts(Object session) {
        return saveContexts(session, null);
    }

    public Map<String, Object> saveContexts(Object session, List<String> contextIds) {
        if (session == null) {
            return null;
        }
        String sessionId = resolveSessionId(session);
        Map<String, Object> states = new LinkedHashMap<>();
        List<String> idsToSave = contextIds == null ? contextIdsForSession(sessionId) : contextIds;

        for (String rawContextId : idsToSave) {
            String processedContextId = processContextId(rawContextId);
            ModelContext context = contextPool.get(sessionId + "_" + processedContextId);
            if (context instanceof SessionModelContext sessionModelContext) {
                states.put(processedContextId, sessionModelContext.saveState());
            }
        }

        saveStateToSession(session, states);
        return states;
    }

    public static void registerProcessor(String processorType, ProcessorFactory factory) {
        PROCESSOR_FACTORY_MAP.put(processorType, factory);
    }

    public static void registerProcessor(String processorType,
                                         Class<? extends SessionModelContext.ContextProcessorPort> processorClass) {
        PROCESSOR_FACTORY_MAP.put(processorType, config -> instantiateProcessor(processorType, processorClass, config));
    }

    public static Set<String> registeredProcessorTypes() {
        return new LinkedHashSet<>(PROCESSOR_FACTORY_MAP.keySet());
    }

    private List<String> contextIdsForSession(String sessionId) {
        List<String> contextIds = new ArrayList<>();
        for (ModelContext context : contextPool.values()) {
            if (sessionId.equals(context.sessionId())) {
                contextIds.add(context.contextId());
            }
        }
        return contextIds;
    }

    /**
     * @return all contexts currently pooled for the given session (unordered).
     */
    public List<ModelContext> getContexts(String sessionId) {
        List<ModelContext> contexts = new ArrayList<>();
        if (sessionId == null) {
            return contexts;
        }
        for (ModelContext context : contextPool.values()) {
            if (sessionId.equals(context.sessionId())) {
                contexts.add(context);
            }
        }
        return contexts;
    }

    private SessionModelContext.ContextProcessorPort createProcessor(String processorType, Object processorConfig) {
        ProcessorFactory factory = PROCESSOR_FACTORY_MAP.get(processorType);
        if (factory == null) {
            throw ErrorHelper.buildError(StatusCode.CONTEXT_EXECUTION_ERROR,
                    "error_msg", "cannot find processor type '" + processorType + "'");
        }
        try {
            return factory.create(processorConfig);
        } catch (RuntimeException ex) {
            throw ErrorHelper.buildError(StatusCode.CONTEXT_EXECUTION_ERROR,
                    "init processor type '" + processorType + "' failed",
                    null,
                    ex,
                    Map.of("error_msg", "init processor type '" + processorType + "' failed"));
        }
    }

    private static SessionModelContext.ContextProcessorPort instantiateProcessor(
            String processorType,
            Class<? extends SessionModelContext.ContextProcessorPort> processorClass,
            Object config) {
        try {
            try {
                return processorClass.getConstructor(config == null ? Object.class : config.getClass())
                        .newInstance(config);
            } catch (NoSuchMethodException ignored) {
                return processorClass.getConstructor(Object.class).newInstance(config);
            }
        } catch (ReflectiveOperationException ex) {
            throw ErrorHelper.buildError(StatusCode.CONTEXT_EXECUTION_ERROR,
                    "init processor type '" + processorType + "' failed",
                    null,
                    ex,
                    Map.of("error_msg", "init processor type '" + processorType + "' failed"));
        }
    }

    private static void loadStateFromSession(ModelContext context, Object session, List<BaseMessage> historyMessages) {
        if (session == null || !(context instanceof SessionModelContext sessionModelContext)) {
            return;
        }
        Map<String, Object> states = asStringObjectMap(readSessionContextState(session).orElse(null));
        if (states == null) {
            return;
        }
        if (historyMessages != null) {
            Map<String, Object> contextState = asStringObjectMap(states.get(context.contextId()));
            if (contextState == null) {
                contextState = new LinkedHashMap<>();
            }
            contextState.put("messages", historyMessages);
            states.put(context.contextId(), contextState);
        }
        sessionModelContext.loadState(states);
    }

    private static void saveStateToSession(Object session, Map<String, Object> states) {
        if (session == null) {
            return;
        }
        if (invokeUpdateState(session, contextUpdate(null))) {
            invokeUpdateState(session, contextUpdate(states));
            return;
        }
        readInner(session).ifPresent(inner -> {
            if (invokeUpdateState(inner, contextUpdate(null))) {
                invokeUpdateState(inner, contextUpdate(states));
            }
        });
    }

    private static Map<String, Object> contextUpdate(Object value) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("context", value);
        return update;
    }

    private static Optional<Object> readSessionContextState(Object session) {
        Optional<Object> directState = invokeStateGetter(session, "getState")
                .or(() -> invokeStateGetter(session, "get_state"));
        if (directState.isPresent()) {
            Map<String, Object> state = asStringObjectMap(directState.get());
            return state == null ? Optional.empty() : Optional.ofNullable(state.get("context"));
        }

        Optional<Object> directContext = invokeContextGetter(session, "getState")
                .or(() -> invokeContextGetter(session, "get_state"));
        if (directContext.isPresent()) {
            return directContext;
        }

        return readInner(session).flatMap(ContextEngine::readSessionContextState);
    }

    private static Optional<Object> invokeStateGetter(Object target, String methodName) {
        try {
            Method method = target.getClass().getMethod(methodName);
            return Optional.ofNullable(method.invoke(target));
        } catch (ReflectiveOperationException ignored) {
            return Optional.empty();
        }
    }

    private static Optional<Object> invokeContextGetter(Object target, String methodName) {
        try {
            Method method = target.getClass().getMethod(methodName, String.class);
            return Optional.ofNullable(method.invoke(target, "context"));
        } catch (ReflectiveOperationException ignored) {
            return Optional.empty();
        }
    }

    private static boolean invokeUpdateState(Object target, Map<String, Object> update) {
        return invokeUpdateMethod(target, "updateState", update)
                || invokeUpdateMethod(target, "update_state", update);
    }

    private static boolean invokeUpdateMethod(Object target, String methodName, Map<String, Object> update) {
        try {
            Method method = target.getClass().getMethod(methodName, Map.class);
            method.invoke(target, update);
            return true;
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }

    private static Optional<Object> readInner(Object target) {
        try {
            Field field = target.getClass().getDeclaredField("_inner");
            field.setAccessible(true);
            return Optional.ofNullable(field.get(target));
        } catch (ReflectiveOperationException ignored) {
            return Optional.empty();
        }
    }

    private static String resolveSessionId(Object session) {
        if (session == null) {
            return DEFAULT_SESSION_ID;
        }
        if (session instanceof SessionPort sessionPort) {
            return sessionPort.getSessionId();
        }
        return invokeString(session, "getSessionId")
                .or(() -> invokeString(session, "get_session_id"))
                .or(() -> readInner(session).flatMap(ContextEngine::resolveSessionIdOptional))
                .orElse(DEFAULT_SESSION_ID);
    }

    private static Optional<String> resolveSessionIdOptional(Object session) {
        return Optional.of(resolveSessionId(session));
    }

    private static Optional<String> invokeString(Object target, String methodName) {
        try {
            Method method = target.getClass().getMethod(methodName);
            Object value = method.invoke(target);
            return value == null ? Optional.empty() : Optional.of(String.valueOf(value));
        } catch (ReflectiveOperationException ignored) {
            return Optional.empty();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asStringObjectMap(Object value) {
        if (value instanceof Map<?, ?> rawMap) {
            Map<String, Object> result = new LinkedHashMap<>();
            rawMap.forEach((key, mapValue) -> result.put(String.valueOf(key), mapValue));
            return result;
        }
        return null;
    }

    public static String processContextId(String contextId) {
        return contextId == null ? DEFAULT_CONTEXT_ID : contextId.replace(".", "_");
    }

    /**
     * Processor factory used by Java registrations.
     *
     * <p>Mirrors Python's processor-class construction in
     * {@code openjiuwen/core/context_engine/context_engine.py}.</p>
     */
    @FunctionalInterface
    public interface ProcessorFactory {
        SessionModelContext.ContextProcessorPort create(Object config);
    }

    /**
     * Narrow session surface consumed by {@link ContextEngine}.
     *
     * <p>Mirrors Python's {@code Session.get_session_id} use in
     * {@code openjiuwen/core/context_engine/context_engine.py}.</p>
     */
    public interface SessionPort {
        String getSessionId();
    }

    /**
     * Processor declaration tuple passed to {@link #createContext}.
     *
     * <p>Mirrors Python's {@code Tuple[str, BaseModel]} processor entries in
     * {@code openjiuwen/core/context_engine/context_engine.py}.</p>
     */
    public record ProcessorSpec(String processorType, Object config) {
    }

    /**
     * Creates a fresh list of processor instances from the given specs.
     * <p>
     * Used by the rail layer to rebuild processor instances when a dynamic model
     * switch requires new processor configurations, without recreating the entire
     * {@link ModelContext}.
     *
     * @param specs processor specifications; may be {@code null} or empty
     * @return a new list of processor instances (empty when specs is null/empty)
     * @since 0.1.15
     */
    public List<SessionModelContext.ContextProcessorPort> createProcessorInstances(List<ProcessorSpec> specs) {
        List<SessionModelContext.ContextProcessorPort> instances = new ArrayList<>();
        if (specs == null) {
            return instances;
        }
        for (ProcessorSpec spec : specs) {
            instances.add(createProcessor(spec.processorType(), spec.config()));
        }
        return instances;
    }
}
