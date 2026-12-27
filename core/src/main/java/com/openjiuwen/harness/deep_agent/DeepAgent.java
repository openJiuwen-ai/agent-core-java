/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.deep_agent;

import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;
import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.utils.IsolatedActions;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.Result;
import com.openjiuwen.core.runner.resourcemanager.ResourceManagerBase;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.controller.ControllerConfig;
import com.openjiuwen.core.controller.modules.EventQueue;
import com.openjiuwen.core.controller.modules.TaskFilter;
import com.openjiuwen.core.controller.modules.TaskManager;
import com.openjiuwen.core.controller.modules.TaskScheduler;
import com.openjiuwen.core.controller.schema.ControllerOutputChunk;
import com.openjiuwen.core.controller.schema.ControllerOutputPayload;
import com.openjiuwen.core.controller.schema.DataFrame;
import com.openjiuwen.core.controller.schema.InputEvent;
import com.openjiuwen.core.controller.schema.TaskInteractionEvent;
import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.core.multitenant.TenantWorkspaceResolver;
import com.openjiuwen.core.multitenant.TmpFileCleaner;
import com.openjiuwen.core.multitenant.workspace.TieredWorkspaceManager;
import com.openjiuwen.core.multitenant.workspace.WorkspaceResolution;
import com.openjiuwen.core.multitenant.workspace.WorkspaceStore;
import com.openjiuwen.core.multitenant.workspace.WorkspaceStoreFactory;
import com.openjiuwen.core.multitenant.workspace.WorkspaceType;
import com.openjiuwen.core.multitenant.workspace.store.LocalWorkspaceStore;
import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.AgentTeamSession;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.PersistenceCheckpointer;
import com.openjiuwen.core.session.checkpointer.step.KvStepJournal;
import com.openjiuwen.core.session.checkpointer.step.PauseRequestRegistry;
import com.openjiuwen.core.session.checkpointer.step.StepBoundary;
import com.openjiuwen.core.session.checkpointer.step.StepCheckpointPolicy;
import com.openjiuwen.core.session.checkpointer.step.StepCheckpointTrigger;
import com.openjiuwen.core.session.checkpointer.step.StepCursor;
import com.openjiuwen.core.session.checkpointer.step.StepJournal;
import com.openjiuwen.core.session.checkpointer.step.StepStatus;
import com.openjiuwen.core.session.state.State;
import com.openjiuwen.core.session.interaction.AgentInterrupt;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.session.stream.StreamCheckpoint;
import com.openjiuwen.core.session.tracer.Tracer;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.singleagent.skills.repository.SkillSandboxTarget;
import com.openjiuwen.core.sysop.Cwd;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.auto_harness.infra.RuntimeExtensionLoader;
import com.openjiuwen.auto_harness.schema.RuntimeExtensionArtifact;
import com.openjiuwen.harness.rails.CallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.rails.TaskCompletionRail;
import com.openjiuwen.harness.rails.TaskPlanningRail;
import com.openjiuwen.harness.rails.security.PermissionInterruptRail;
import com.openjiuwen.harness.rails.skills.SkillUseRail;
import com.openjiuwen.harness.rails.subagent.SessionRail;
import com.openjiuwen.harness.rails.subagent.SubagentRail;
import com.openjiuwen.harness.harness_config.HarnessConfig;
import com.openjiuwen.harness.harness_config.HarnessConfigBuilder;
import com.openjiuwen.harness.harness_config.HarnessConfigLoader;
import com.openjiuwen.harness.harness_config.ResolvedHarnessConfig;
import com.openjiuwen.harness.schema.AgentMode;
import com.openjiuwen.harness.schema.DeepAgentState;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.schema.config.DeepAgentConfigConverter;
import com.openjiuwen.harness.schema.config.ModelConfigEntry;
import com.openjiuwen.harness.schema.config.ModelConfigMapper;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.security.PermissionFactory;
import com.openjiuwen.harness.subagents.SubAgentConfig;
import com.openjiuwen.spi.store.BaseKVStore;

import com.openjiuwen.harness.task_loop.CoreTaskLoopEventExecutor;
import com.openjiuwen.harness.task_loop.LoopCoordinator;
import com.openjiuwen.harness.task_loop.TaskLoopController;
import com.openjiuwen.harness.task_loop.TaskLoopEventHandler;
import com.openjiuwen.harness.task_loop.TaskLoopEventExecutor;
import com.openjiuwen.harness.task_loop.TaskIterationContext;
import com.openjiuwen.harness.tools.CheckpointerRedisTodoStorageProvider;
import com.openjiuwen.harness.tools.SessionToolkit;
import com.openjiuwen.harness.workspace.DirectoryBuilder;
import com.openjiuwen.harness.workspace.Workspace;

import com.google.common.base.Throwables;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Minimal Java baseline for the Python DeepAgent public surface.
 */
@Getter
public class DeepAgent implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(DeepAgent.class.getName());

    /** Bounded pool for task-loop stream sessions (issue #70 / 483bdfe0). */
    private static final ExecutorService STREAM_EXECUTOR =
            OpenJiuwenExecutors.newBoundedModulePool("deep-agent-stream", true);

    /** Bounded pool so invoke returns a Future while steer/followUp can run concurrently. */
    private static final ExecutorService INVOKE_EXECUTOR =
            OpenJiuwenExecutors.newBoundedModulePool("deep-agent-invoke", true);

    /**
     * Internal round-result marker: this round already forwarded the inner agent's answer frame.
     * The task loop reads it from the last round and removes it before the round result is used
     * any further, so it never leaves core.
     */
    private static final String INNER_ANSWER_FORWARDED_KEY = "_inner_answer_forwarded";

    /**
     * Round-level execution trajectory keys. The task loop executor and the rails read them from
     * the round result inside core; a result package leaving core never carries them.
     */
    private static final List<String> ROUND_TRAJECTORY_KEYS = List.of("messages", "tool_calls",
            "stream_chunks", "streamChunks", "chunks", "inner_stream");

    private final AgentCard card;
    private final DeepAgentConfig config;
    private Workspace workspace;
    private ReActAgent agent;
    private Object reactAgentOverride;
    private Object railSysOperation;
    private final List<String> pendingHarnessConfigs = new CopyOnWriteArrayList<>();
    private volatile boolean invokeActive;
    private volatile boolean autoInvokeScheduled;
    private AgentMode currentMode;

    /**
     * Instance-unique owner token for global resource registration. It is
     * the ownership key this instance uses when claiming shared registry
     * entries (tools, system operations): equivalent registrations from
     * different instances are shared, and a destroying instance only
     * releases its own claims.
     *
     * @since 0.1.16
     */
    private final String ownerToken;

    /**
     * CopyOnWriteArrayList<>.
     *
     * @since 0.1.7
     */
    private final List<Object> registeredRails = new CopyOnWriteArrayList<>();
    private final Set<DeepAgentRail> railsBoundToAgent = ConcurrentHashMap.newKeySet();
    private final List<Object> registeredTools = new CopyOnWriteArrayList<>();
    private final List<McpServerConfig> registeredMcps = new CopyOnWriteArrayList<>();

    /**
     * Destroy steps that failed: written only by the single
     * thread that owns the destroy sequence, read by
     * {@code reportDestroyResidue} to keep the residue visible.
     *
     * @since 0.1.16
     */
    private final List<String> destroyStepFailures = new ArrayList<>();

    /**
     * Lifecycle state: volatile so getters and entry-point
     * guards read it lock-free; every transition is serialized by
     * {@code lifecycleLock}.
     *
     * @since 0.1.15
     */
    @Getter(AccessLevel.NONE)
    private volatile LifecycleState lifecycleState = LifecycleState.NEW;

    /**
     * In-flight initialization marker, guarded by {@code lifecycleLock}:
     * concurrent first callers wait until the winner commits or rolls
     * back instead of racing the registration sequence.
     *
     * @since 0.1.16
     */
    @Getter(AccessLevel.NONE)
    private boolean isInitInFlight;

    /**
     * Serializes lifecycle state transitions (init claim, commit,
     * rollback, destroy entry). Never held while registration code runs.
     *
     * @since 0.1.16
     */
    @Getter(AccessLevel.NONE)
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    /**
     * Signalled when an in-flight initialization commits or rolls back,
     * so waiting initialization callers and a waiting destroy proceed.
     *
     * @since 0.1.16
     */
    @Getter(AccessLevel.NONE)
    private final Condition initDone = lifecycleLock.newCondition();
    private SessionToolkit sessionToolkit;
    private TenantWorkspaceResolver workspaceResolver;
    private TieredWorkspaceManager tieredWorkspaceManager;
    private TmpFileCleaner tmpFileCleaner;
    private LoopCoordinator loopCoordinator;
    private final Map<String, LoopCoordinator> sessionLoopCoordinators = new ConcurrentHashMap<>();
    private final Map<String, AgentSessionApi> activeInnerStreamingSessions = new ConcurrentHashMap<>();
    private final Set<String> pendingInnerStreamCancellations = ConcurrentHashMap.newKeySet();
    private TaskLoopController loopController;
    private TaskManager taskManager;
    private TaskScheduler taskScheduler;
    private EventQueue eventQueue;
    private TaskLoopEventHandler eventHandler;
    private final Set<String> activeTaskLoopSessions = ConcurrentHashMap.newKeySet();
    private Path planFilePath;
    private TaskCompletionRail taskCompletionRail;
    @Setter
    private BaseKVStore kvStore;
    private com.openjiuwen.harness.schema.CompletionPromiseEvaluator completionPromiseEvaluator;
    private boolean isExplicitCompletionPolicy;

    /** Step boundary trigger coordinating policy evaluation, cursor persistence, and audit. */
    private StepCheckpointTrigger stepCheckpointTrigger =
            new StepCheckpointTrigger(
                    null,
                    null,
                    StepCheckpointPolicy.STEP_AUTO);

    public DeepAgent() {
        this(null, null, null);
    }

    public DeepAgent(AgentCard card) {
        this(card, DeepAgentConfig.builder().build(), null);
    }

    /**
     * DeepAgent.
     *
     * <p>Delegates to
     * {@link #DeepAgent(AgentCard, DeepAgentConfig, Workspace, String)}
     * with a self-generated owner token.</p>
     *
     * @param card card
     * @param config config
     * @param workspace workspace
     * @since 0.1.7
     */
    public DeepAgent(AgentCard card, DeepAgentConfig config, Workspace workspace) {
        this(card, config, workspace, null);
    }

    /**
     * DeepAgent with an explicit owner token.
     *
     * <p>The owner token is the ownership key this instance uses when
     * claiming shared global registry entries: equivalent registrations
     * from different instances are shared, and a destroying instance only
     * releases its own claims. A null token is replaced by a generated
     * one, so every instance ends up with a unique token.</p>
     *
     * @param card card
     * @param config config
     * @param workspace workspace
     * @param ownerToken owner token for global resource registration
     * @since 0.1.16
     */
    public DeepAgent(AgentCard card, DeepAgentConfig config, Workspace workspace, String ownerToken) {
        this.card = card != null ? card : AgentCard.builder().name("deep_agent").description("DeepAgent").build();
        this.config = config != null ? config : DeepAgentConfig.builder().build();
        if (workspace != null) {
            this.workspace = workspace;
        } else if (this.config.getWorkspacePath() != null && !this.config.getWorkspacePath().isBlank()) {
            this.workspace = new Workspace(
                    this.config.getWorkspacePath(),
                    this.config.getLanguage());
        } else {
            this.workspace = null;
        }
        this.ownerToken = ownerToken != null ? ownerToken : newOwnerToken(this.card);
        this.agent = new ReActAgent(this.card);
        this.agent.setOwnerToken(this.ownerToken);
        this.currentMode = this.config.getDefaultMode();
        reconcileModelConfigs();
        this.agent.configure(buildReActAgentConfig());
        Model configuredModel = resolveConfiguredModel();
        if (configuredModel != null) {
            this.agent.setLlm(configuredModel);
        }
        if (this.config.isEnableTenantIsolation()) {
            String basePath = this.config.getTenantDataRoot() != null
                    ? this.config.getTenantDataRoot() : this.config.getWorkspacePath();
            this.workspaceResolver = new TenantWorkspaceResolver(basePath);
            this.tmpFileCleaner = new TmpFileCleaner(
                    this.config.getTmpTtl(), this.config.getTmpTtlScanInterval(), basePath, this.workspaceResolver);
            this.tmpFileCleaner.start();
        }
    }

    /**
     * Check if tenant isolation is enabled.
     *
     * @return true if tenant isolation is enabled
     * @since 0.1.13
     */
    public boolean isTenantIsolationEnabled() {
        return config != null && config.isEnableTenantIsolation();
    }

    private ReActAgentConfig buildReActAgentConfig() {
        ReActAgentConfig runtimeConfig = ReActAgentConfig.builder()
                .promptTemplateName(this.config.getPromptMode())
                .promptLanguage(this.config.getLanguage())
                .build()
                .configurePromptTemplate(java.util.List.of(
                        java.util.Map.of("role", "system", "content", this.config.getSystemPrompt())
                ))
                .configureMaxIterations(this.config.getMaxIterations())
                .configureMaxParallelToolCalls(this.config.getMaxParallelToolCalls())
                .configureFailTaskOnToolError(this.config.isShouldFailTaskOnToolError());
        runtimeConfig.setEnableKvCacheAffinity(this.config.isEnableKvCacheAffinity());
        if (this.config.getContextEngineConfig() != null) {
            runtimeConfig.setContextEngineConfig(this.config.getContextEngineConfig());
        }
        runtimeConfig.setStepCheckpointPolicy(this.config.getStepCheckpointPolicy());
        applyModelConfig(runtimeConfig, this.config.getModel());
        applyBackendConfig(runtimeConfig, this.config.getBackend());
        return runtimeConfig;
    }

    private void applyModelConfig(ReActAgentConfig runtimeConfig, Object modelConfig) {
        if (runtimeConfig == null || modelConfig == null) {
            return;
        }
        if (modelConfig instanceof Model model) {
            ModelRequestConfig requestConfig = model.getModelConfig();
            ModelClientConfig clientConfig = model.getModelClientConfig();
            if (requestConfig != null) {
                runtimeConfig.setModelConfigObj(requestConfig);
                if (requestConfig.getModelName() != null) {
                    runtimeConfig.setModelName(requestConfig.getModelName());
                }
            }
            if (clientConfig != null) {
                runtimeConfig.setModelClientConfig(clientConfig);
                runtimeConfig.setModelProvider(clientConfig.getClientProvider());
                runtimeConfig.setApiKey(clientConfig.getApiKey());
                runtimeConfig.setApiBase(clientConfig.getApiBase());
            }
            return;
        }
        if (modelConfig instanceof ModelRequestConfig requestConfig) {
            runtimeConfig.setModelConfigObj(requestConfig);
            if (requestConfig.getModelName() != null) {
                runtimeConfig.setModelName(requestConfig.getModelName());
            }
            return;
        }
        if (modelConfig instanceof String modelName && !modelName.isBlank()) {
            runtimeConfig.configureModel(modelName);
            return;
        }
        if (modelConfig instanceof Map<?, ?> modelMap) {
            ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                    .modelName(string(firstPresent(modelMap, new String[] {"model", "model_name", "modelName"})))
                    .temperature(doubleOrDefault(firstPresent(modelMap, new String[] {"temperature"}), 0.7))
                    .topP(doubleOrDefault(firstPresent(modelMap, new String[] {"top_p", "topP"}), 1.0))
                    .maxTokens(integerValue(firstPresent(modelMap, new String[] {"max_tokens", "maxTokens"})))
                    .stop(string(firstPresent(modelMap, new String[] {"stop"})))
                    .user(string(firstPresent(modelMap, new String[] {"user"})))
                    .seed(integerValue(firstPresent(modelMap, new String[] {"seed"})))
                    .extraFields(extraFields(modelMap, "model", "model_name", "modelName", "temperature", "top_p",
                            "topP", "max_tokens", "maxTokens", "stop", "user", "seed"))
                    .build();
            runtimeConfig.setModelConfigObj(requestConfig);
            if (requestConfig.getModelName() != null) {
                runtimeConfig.setModelName(requestConfig.getModelName());
            }
        }
    }

    private void applyBackendConfig(ReActAgentConfig runtimeConfig, Object backendConfig) {
        if (runtimeConfig == null || backendConfig == null) {
            return;
        }
        if (backendConfig instanceof ModelClientConfig clientConfig) {
            runtimeConfig.setModelClientConfig(clientConfig);
            runtimeConfig.setModelProvider(clientConfig.getClientProvider());
            runtimeConfig.setApiKey(clientConfig.getApiKey());
            runtimeConfig.setApiBase(clientConfig.getApiBase());
            return;
        }
        if (backendConfig instanceof String provider && !provider.isBlank()) {
            runtimeConfig.setModelProvider(provider);
            return;
        }
        if (backendConfig instanceof Map<?, ?> backendMap) {
            String provider = string(firstPresent(backendMap, new String[] {"client_provider", "clientProvider",
                    "model_provider", "modelProvider", "provider", "backend"}));
            String apiKey = string(firstPresent(backendMap, new String[] {"api_key", "apiKey"}));
            String apiBase = string(firstPresent(
                    backendMap,
                    new String[] {"api_base", "apiBase", "base_url", "baseUrl"}));
            if (provider == null || apiKey == null || apiBase == null) {
                return;
            }
            ModelClientConfig.ModelClientConfigBuilder clientConfigBuilder = ModelClientConfig.builder()
                    .clientId(string(firstPresent(backendMap, new String[] {"client_id", "clientId"})))
                    .clientProvider(provider)
                    .apiKey(apiKey)
                    .apiBase(apiBase)
                    .maxRetries(intOrDefault(firstPresent(backendMap, new String[] {"max_retries", "maxRetries"}), 2))
                    .verifySsl(booleanOrDefault(
                            firstPresent(backendMap, new String[] {"verify_ssl", "verifySsl"}),
                            true))
                    .sslCert(string(firstPresent(backendMap, new String[] {"ssl_cert", "sslCert"})))
                    .headers(headers(firstPresent(backendMap, new String[] {"headers"})));
            Object legacyTimeout = firstPresent(backendMap, new String[] {"timeout"});
            if (legacyTimeout != null) {
                clientConfigBuilder.timeout(doubleOrDefault(legacyTimeout, 60.0));
            }
            applyTieredTimeoutKeys(clientConfigBuilder, backendMap);
            applyRetrySwitchKeys(clientConfigBuilder, backendMap);
            ModelClientConfig clientConfig = clientConfigBuilder.build();
            runtimeConfig.setModelClientConfig(clientConfig);
            runtimeConfig.setModelProvider(provider);
            runtimeConfig.setApiKey(apiKey);
            runtimeConfig.setApiBase(apiBase);
        }
    }

    private static void applyTieredTimeoutKeys(ModelClientConfig.ModelClientConfigBuilder clientConfigBuilder,
            Map<?, ?> backendMap) {
        Object connectTimeoutSeconds = firstPresent(backendMap,
                new String[] {"connect_timeout_seconds", "connectTimeoutSeconds"});
        if (connectTimeoutSeconds != null) {
            clientConfigBuilder.connectTimeoutSeconds(
                    ModelClientConfig.validateConnectTimeoutSeconds(
                            doubleOrDefault(connectTimeoutSeconds, 10.0)));
        }
        Object streamIdleSeconds = firstPresent(backendMap,
                new String[] {"stream_idle_seconds", "streamIdleSeconds"});
        if (streamIdleSeconds != null) {
            clientConfigBuilder.streamIdleSeconds(
                    ModelClientConfig.validateStreamIdleSeconds(
                            doubleOrDefault(streamIdleSeconds, 600.0)));
        }
    }

    private static void applyRetrySwitchKeys(ModelClientConfig.ModelClientConfigBuilder clientConfigBuilder,
            Map<?, ?> backendMap) {
        Object retryOnRateLimit = firstPresent(backendMap,
                new String[] {"retry_on_rate_limit", "retryOnRateLimit"});
        if (retryOnRateLimit != null) {
            clientConfigBuilder.retryOnRateLimit(booleanOrDefault(retryOnRateLimit, true));
        }
        Object retryOnTemporary = firstPresent(backendMap,
                new String[] {"retry_on_temporary", "retryOnTemporary"});
        if (retryOnTemporary != null) {
            clientConfigBuilder.retryOnTemporary(booleanOrDefault(retryOnTemporary, true));
        }
    }

    private Model resolveConfiguredModel() {
        Object modelConfig = this.config.getModel();
        if (modelConfig instanceof Model model) {
            return model;
        }
        if (modelConfig instanceof Supplier<?> supplier) {
            Object supplied = supplier.get();
            return supplied instanceof Model model ? model : null;
        }
        if (modelConfig instanceof String modelId && !modelId.isBlank()) {
            try {
                Object isResolved = Runner.resourceMgr().getModel(modelId, null).toCompletableFuture().getNow(null);
                if (isResolved instanceof Model model) {
                    return model;
                }
            } catch (RuntimeException ignored) {
                // A plain model name is still valid ReActAgentConfig; only resource ids resolve here.
            }
        }
        return nullValue();
    }

    /**
     * Reconciles {@code modelConfigs} with {@code model}/{@code backend} and registers models.
     *
     * @since 0.1.15
     */
    private void reconcileModelConfigs() {
        List<ModelConfigEntry> entries = this.config.getModelConfigs();
        if (entries == null) {
            entries = new ArrayList<>();
            this.config.setModelConfigs(entries);
        }
        mergeModelBackend(entries);
        if (entries.isEmpty()) {
            return;
        }
        validateAndNormalizeEntries(entries);
        registerModelsAndSetDefault(entries);
    }

    private void validateAndNormalizeEntries(List<ModelConfigEntry> entries) {
        Set<String> seenIds = new HashSet<>();
        boolean hasDefault = false;
        for (ModelConfigEntry entry : entries) {
            if (entry.getModelId() == null || entry.getModelId().isBlank()) {
                String generatedId = buildModelId(
                        entry.getModelConfig() != null ? entry.getModelConfig().getModelName() : null,
                        entry.getModelClient() != null ? entry.getModelClient().getClientProvider() : null);
                Loggers.AGENT.warning("modelConfigs entry has blank modelId, generated: {}", generatedId);
                entry.setModelId(generatedId);
            }
            if (!seenIds.add(entry.getModelId())) {
                throw new IllegalArgumentException("duplicate modelId in modelConfigs: " + entry.getModelId());
            }
            if (entry.isDefault()) {
                if (hasDefault) {
                    throw new IllegalArgumentException("modelConfigs has more than one default entry");
                }
                hasDefault = true;
            }
        }
        if (!hasDefault) {
            entries.get(0).setDefault(true);
        }
    }

    private void mergeModelBackend(List<ModelConfigEntry> entries) {
        Object modelObj = this.config.getModel();
        Object backendObj = this.config.getBackend();
        if (modelObj == null || backendObj == null) {
            return;
        }
        Optional<ModelRequestConfig> modelReqConfig = extractModelRequestConfig(modelObj);
        Optional<ModelClientConfig> modelClientConfig = extractModelClientConfig(backendObj);
        String modelId = buildModelId(
                modelReqConfig.map(ModelRequestConfig::getModelName).orElse(null),
                modelClientConfig.map(ModelClientConfig::getClientProvider).orElse(null));
        boolean hasMatchingEntry = entries.stream().anyMatch(entry -> Objects.equals(entry.getModelId(), modelId));
        if (!hasMatchingEntry) {
            entries.add(ModelConfigEntry.builder()
                    .modelId(modelId)
                    .isDefault(entries.stream().noneMatch(ModelConfigEntry::isDefault))
                    .modelConfig(modelReqConfig.orElse(null))
                    .modelClient(modelClientConfig.orElse(null))
                    .build());
        }
    }

    private void registerModelsAndSetDefault(List<ModelConfigEntry> entries) {
        for (ModelConfigEntry entry : entries) {
            if (!Runner.resourceMgr().listModelIds().contains(entry.getModelId())) {
                ModelConfigEntry registered = entry;
                Runner.resourceMgr().addModel(registered.getModelId(), () -> {
                    ModelClientConfig client = registered.getModelClient();
                    ModelRequestConfig request = registered.getModelConfig();
                    if (client != null && request != null) {
                        return new Model(client, request);
                    }
                    return null;
                }, null);
            }
        }
        for (ModelConfigEntry entry : entries) {
            if (!entry.isDefault()) {
                continue;
            }
            // Only set the process-global default when none is set yet.
            // Preserves an existing global default from other agents or prior calls.
            String currentDefault = Runner.resourceMgr().getDefaultModelId();
            if (currentDefault == null) {
                Runner.resourceMgr().setDefaultModelId(entry.getModelId());
            } else {
                Loggers.AGENT.warning(
                        "Skip setting global default model to \"{}\": global default already set to \"{}\"",
                        entry.getModelId(), currentDefault);
            }
            if (this.config.getModel() == null && this.config.getBackend() == null) {
                this.config.setModel(entry.getModelConfig());
                this.config.setBackend(entry.getModelClient());
            }
            break;
        }
    }

    private String buildModelId(String modelName, String provider) {
        StringBuilder builder = new StringBuilder();
        if (modelName != null && !modelName.isBlank()) {
            builder.append(modelName);
        }
        if (provider != null && !provider.isBlank()) {
            if (!builder.isEmpty()) {
                builder.append('@');
            }
            builder.append(provider);
        }
        if (builder.isEmpty()) {
            builder.append("model-").append(Integer.toHexString(System.identityHashCode(this)));
        }
        return builder.toString();
    }

    private Optional<ModelRequestConfig> extractModelRequestConfig(Object modelObj) {
        if (modelObj == null) {
            return Optional.empty();
        }
        if (modelObj instanceof Model model) {
            return Optional.ofNullable(model.getModelConfig());
        }
        if (modelObj instanceof ModelRequestConfig requestConfig) {
            return Optional.of(requestConfig);
        }
        if (modelObj instanceof String modelName && !modelName.isBlank()) {
            return Optional.of(ModelRequestConfig.builder().modelName(modelName).build());
        }
        if (modelObj instanceof Map<?, ?> modelMap) {
            return Optional.of(ModelRequestConfig.builder()
                    .modelName(string(firstPresent(modelMap, new String[] {"model", "model_name", "modelName"})))
                    .temperature(doubleOrDefault(firstPresent(modelMap, new String[] {"temperature"}), 0.7))
                    .topP(doubleOrDefault(firstPresent(modelMap, new String[] {"top_p", "topP"}), 1.0))
                    .maxTokens(integerValue(firstPresent(modelMap, new String[] {"max_tokens", "maxTokens"})))
                    .stop(string(firstPresent(modelMap, new String[] {"stop"})))
                    .user(string(firstPresent(modelMap, new String[] {"user"})))
                    .seed(integerValue(firstPresent(modelMap, new String[] {"seed"})))
                    .extraFields(extraFields(modelMap, "model", "model_name", "modelName", "temperature", "top_p",
                            "topP", "max_tokens", "maxTokens", "stop", "user", "seed"))
                    .build());
        }
        return Optional.empty();
    }

    private Optional<ModelClientConfig> extractModelClientConfig(Object backendObj) {
        return ModelConfigMapper.toClientConfig(backendObj);
    }

    private static Object firstPresent(Map<?, ?> source, String[] keys) {
        if (source == null || keys == null) {
            return nullValue();
        }
        for (String key : keys) {
            if (source.containsKey(key)) {
                return source.get(key);
            }
        }
        return nullValue();
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Double doubleValue(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value != null) {
            try {
                return Double.parseDouble(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                return nullValue();
            }
        }
        return nullValue();
    }

    private static double doubleOrDefault(Object value, double isFallback) {
        Double parsed = doubleValue(value);
        if (parsed != null) {
            return parsed;
        }
        return isFallback;
    }

    private static Integer integerValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value != null) {
            try {
                return Integer.parseInt(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                return nullValue();
            }
        }
        return nullValue();
    }

    private static int intOrDefault(Object value, int isFallback) {
        Integer parsed = integerValue(value);
        if (parsed != null) {
            return parsed;
        }
        return isFallback;
    }

    private static boolean booleanOrDefault(Object value, boolean isFallback) {
        if (value instanceof Boolean boolValue) {
            return boolValue;
        }
        if (value != null) {
            return Boolean.parseBoolean(String.valueOf(value));
        }
        return isFallback;
    }

    private static Map<String, Object> extraFields(Map<?, ?> source, String... consumedKeys) {
        Map<String, Object> extras = new LinkedHashMap<>();
        if (source == null) {
            return extras;
        }
        List<String> consumed = List.of(consumedKeys);
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (entry.getKey() != null && !consumed.contains(String.valueOf(entry.getKey()))) {
                extras.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return extras;
    }

    private static Map<String, String> headers(Object value) {
        Map<String, String> normalized = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    normalized.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                }
            }
        }
        return normalized;
    }

    /**
     * Ensures the registration sequence ran exactly once.
     * Concurrent first callers wait for the in-flight initialization
     * instead of racing it; a failed attempt rolls the state back to NEW
     * and propagates the original failure, so a retry re-runs the
     * idempotent sequence; after destroy the call is rejected.
     *
     * @since 0.1.7
     */
    public void ensureInitialized() {
        if (!awaitOrClaimInitialization()) {
            return;
        }
        Set<Object> railsBefore = Set.copyOf(registeredRails);
        IsolatedActions.IsolatedOutcome<Void> outcome = IsolatedActions.callIsolated(() -> {
            runInitializationSequence();
            completeInitialization(true);
            return null;
        });
        if (outcome.hasFailure()) {
            Throwable failure = outcome.failure();
            // Required rollback channel: any failure in the registration
            // sequence — including Errors — must restore NEW so callers can
            // retry. The rollback runs BEFORE completeInitialization
            // releases the waiting threads: a waiter that claims
            // INITIALIZING immediately would otherwise re-run the sequence
            // against half-rolled-back state.
            rollbackRailsRegisteredByFailedSequence(railsBefore);
            completeInitialization(false);
            if (failure instanceof Error error) {
                throw error;
            }
            if (failure instanceof RuntimeException runtimeFailure) {
                throw runtimeFailure;
            }
            throw new IllegalStateException("unexpected checked failure in the registration sequence", failure);
        }
    }

    /**
     * Rolls back rail registrations a failed registration sequence left
     * behind: newly registered rails are unbound from the inner agent
     * (removing their global callback entries) and leave the tracking
     * lists, so a retry re-runs the full sequence instead of being
     * short-circuited by the residue. Rails registered before the failed
     * attempt are kept registered.
     *
     * @param railsBefore rails registered before the failed attempt
     * @since 0.1.16
     */
    private void rollbackRailsRegisteredByFailedSequence(Set<Object> railsBefore) {
        for (Object rail : List.copyOf(registeredRails)) {
            if (railsBefore.contains(rail)) {
                continue;
            }
            rollbackSingleRail(rail);
            registeredRails.remove(rail);
        }
    }

    /**
     * Releases one rail a failed registration sequence left behind: deep
     * rails are unbound from the inner agent, business rails are
     * unregistered; rails registered before the failed attempt stay.
     *
     * @param rail the rail to roll back
     * @since 0.1.16
     */
    private void rollbackSingleRail(Object rail) {
        if (!(rail instanceof AgentRail agentRail)) {
            return;
        }
        if (rail instanceof DeepAgentRail deepAgentRail) {
            unbindDeepAgentRailFromAgent(deepAgentRail);
            return;
        }
        if (agent != null) {
            agent.unregisterRail(agentRail).toCompletableFuture().join();
        }
    }

    /**
     * Returns whether the registration sequence committed.
     *
     * @return true only while the lifecycle state is INITIALIZED
     * @since 0.1.16
     */
    public boolean isInitialized() {
        return lifecycleState == LifecycleState.INITIALIZED;
    }

    /**
     * Returns whether destroy was entered. DESTROYED is terminal.
     *
     * @return true only after destroy was entered
     * @since 0.1.16
     */
    public boolean isDestroyed() {
        return lifecycleState == LifecycleState.DESTROYED;
    }

    /**
     * Rejects initialization after destroy, returns early once
     * initialized, claims INITIALIZING for the first caller, and makes
     * concurrent callers wait; after a rollback to NEW a waiting caller
     * claims the retry itself.
     *
     * @return true when the caller must run the registration sequence
     */
    private boolean awaitOrClaimInitialization() {
        lifecycleLock.lock();
        try {
            while (true) {
                if (lifecycleState == LifecycleState.DESTROYED) {
                    throw new IllegalStateException("agent already destroyed, initialization rejected");
                }
                if (lifecycleState == LifecycleState.INITIALIZED) {
                    return false;
                }
                if (!isInitInFlight) {
                    lifecycleState = LifecycleState.INITIALIZING;
                    isInitInFlight = true;
                    return true;
                }
                try {
                    initDone.await();
                } catch (InterruptedException e) {
                    // G.CON.10: no interrupt restore; abort this wait with
                    // an IllegalStateException carrying the cause.
                    throw new IllegalStateException("interrupted while awaiting initialization", e);
                }
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * The registration sequence: config tools, pending MCP servers,
     * rails, external MCP sync, permission rail, task-loop runtime.
     */
    private void runInitializationSequence() {
        registerConfiguredTools();
        // Register config.mcps before rails (Python _register_pending_mcps).
        registerPendingMcps();
        initWorkspace();
        registerConfiguredRails();
        // Sync MCP servers already registered externally (e.g. ResourceMgr.addMcpServer).
        syncMcpServersFromResourceMgr();
        registerPermissionRailIfNeeded();
        if (config.isEnableTaskLoop()) {
            ensureTaskLoopRuntime();
        }
    }

    private void registerConfiguredTools() {
        if (config.getTools() != null) {
            for (Object tool : config.getTools()) {
                registerConfiguredTool(tool);
            }
        }
    }

    private void registerConfiguredRails() {
        if (config.getRails() != null) {
            for (Object rail : config.getRails()) {
                setupSingleRail(rail);
            }
        }
    }

    private void registerPermissionRailIfNeeded() {
        if (config.getPermissions() == null) {
            return;
        }
        Object enabledFlag = config.getPermissions().get("enabled");
        // Consistent with PermissionEngine.boolOrDefault(config.get("enabled"), true):
        // when "enabled" is missing (null), default to true; only explicit false disables.
        if (enabledFlag instanceof Boolean isDisabled && !isDisabled) {
            return;
        }
        PermissionInterruptRail rail = PermissionFactory.buildPermissionInterruptRail(
                config.getPermissions(),
                config.getPermissionHost(),
                workspaceRootPath()
        );
        if (rail == null) {
            return;
        }
        rail.init(this);
        registeredRails.add(rail);
        if (agent != null && railsBoundToAgent.add(rail)) {
            agent.registerRail(rail).toCompletableFuture().join();
        }
    }

    /**
     * Runs the per-rail setup for one configured rail: binds deep rails to
     * the workspace and sys-operation, registers business rails on the
     * inner agent, invokes rail init hooks, records the completion rail,
     * and binds deep rails to the inner agent.
     *
     * @param rail the configured rail to set up
     * @since 0.1.16
     */
    private void setupSingleRail(Object rail) {
        if (rail instanceof AgentRail agentRail) {
            if (rail instanceof DeepAgentRail deepAgentRail) {
                deepAgentRail.setWorkspace(this.workspace);
                deepAgentRail.setSysOperation(this.config.getSysOperation());
            } else {
                agent.registerRail(agentRail);
            }
        }
        if (rail instanceof SkillUseRail skillUseRail) {
            skillUseRail.init(this);
        } else {
            try {
                Method init = rail.getClass().getMethod("init", DeepAgent.class);
                init.invoke(rail, this);
            } catch (ReflectiveOperationException ignored) {
                // rail has no deep_agent-specific init
            }
        }
        if (rail instanceof TaskCompletionRail completionRail) {
            taskCompletionRail = completionRail;
        }
        registerDeepRail(rail);
        if (rail instanceof DeepAgentRail deepAgentRail) {
            bindDeepAgentRailToAgent(deepAgentRail);
        }
    }

    /**
     * Commits to INITIALIZED on success or rolls back to NEW on failure.
     * When destroy already occupied DESTROYED the terminal state wins:
     * the commit does not override it and the rollback keeps it, the
     * destroy sequence owns the cleanup of whatever was registered.
     *
     * @param isSuccess whether the registration sequence completed
     */
    private void completeInitialization(boolean isSuccess) {
        lifecycleLock.lock();
        try {
            if (lifecycleState == LifecycleState.INITIALIZING) {
                lifecycleState = isSuccess ? LifecycleState.INITIALIZED : LifecycleState.NEW;
            }
            isInitInFlight = false;
            initDone.signalAll();
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * Aligns with Python {@code DeepAgent._needs_workspace_init}.
     */
    private boolean needsWorkspaceInit() {
        return workspace != null
                && config != null
                && config.getSysOperation() != null
                && config.isAutoCreateWorkspace();
    }

    /**
     * Materialize the workspace schema. Skips when the root already has {@code .workspace},
     * matching Python {@code init_workspace}. Relative paths and the process CWD are also
     * skipped so factory tests using {@code ./repo} / default {@code ./} do not write into
     * the project tree.
     */
    private void initWorkspace() {
        if (!needsWorkspaceInit()) {
            return;
        }
        Path root = workspace.root();
        if (!shouldMaterializeWorkspace(root)) {
            return;
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        try {
            new DirectoryBuilder(normalizedRoot.toString()).build(workspace.getDirectories());
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to initialize workspace at " + normalizedRoot, ex);
        }
    }

    private static boolean shouldMaterializeWorkspace(Path root) {
        if (root == null || !root.isAbsolute()) {
            return false;
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path cwd = Path.of("").toAbsolutePath().normalize();
        return !normalizedRoot.equals(cwd) && !Files.exists(normalizedRoot.resolve(".workspace"));
    }

    /**
     * Registers config-declared MCP servers into ResourceMgr and AbilityManager.
     * Aligns with Python {@code _register_pending_mcps}.
     */
    private void registerPendingMcps() {
        if (config.getMcps() == null || config.getMcps().isEmpty()) {
            return;
        }
        for (McpServerConfig mcpConfig : config.getMcps()) {
            registerOnePendingMcp(mcpConfig);
        }
    }

    /**
     * Registers a single config-declared MCP server, or re-tags an identical
     * existing one. Concurrent registrations of the same server id are
     * serialized and made idempotent by the tool manager's per-server lock.
     *
     * @param mcpConfig MCP server config from DeepAgent configuration
     * @since 0.1.14
     */
    private void registerOnePendingMcp(McpServerConfig mcpConfig) {
        mcpConfig.normalizeServerId();
        McpServerConfig existing = Runner.resourceMgr().getMcpServerConfig(mcpConfig.getServerId());
        if (existing == null) {
            addNewPendingMcp(mcpConfig);
        } else {
            retagExistingPendingMcp(existing, mcpConfig);
        }
        agent.getAbilityManager().add(mcpConfig);
        if (!registeredMcps.contains(mcpConfig)) {
            registeredMcps.add(mcpConfig);
        }
    }

    /**
     * Adds a new MCP server, or adopts an equivalent concurrent registration.
     * Other registration errors remain visible to the caller.
     *
     * @param mcpConfig MCP server config to add
     * @since 0.1.14
     */
    private void addNewPendingMcp(McpServerConfig mcpConfig) {
        List<Result<String>> results = Runner.resourceMgr().addMcpServer(mcpConfig, card.getId(), null);
        if (results.stream().anyMatch(DeepAgent::isDuplicateMcpRegistration)) {
            McpServerConfig existing = Runner.resourceMgr().getMcpServerConfig(mcpConfig.getServerId());
            if (existing != null) {
                retagExistingPendingMcp(existing, mcpConfig);
                return;
            }
        }
        throwIfAddMcpFailed(results, mcpConfig);
    }

    private static boolean isDuplicateMcpRegistration(Result<String> result) {
        // ResourceMgr's legacy duplicate error is distinct from connection/discovery failures.
        return result.isError() && result.getError() instanceof IllegalArgumentException error
                && "MCP server id already exists".equals(error.getMessage());
    }

    private static void throwIfAddMcpFailed(List<Result<String>> results, McpServerConfig mcpConfig) {
        for (Result<String> result : results) {
            if (!result.isError()) {
                continue;
            }
            Object error = result.getError();
            if (error instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw ErrorHelper.buildError(StatusCode.RESOURCE_MCP_SERVER_ADD_ERROR, "server_config",
                    String.valueOf(mcpConfig), "reason",
                    error != null ? String.valueOf(error) : "add_mcp_server failed");
        }
    }

    /**
     * Throws when a ResourceMgr add result is an error.
     *
     * @param result add result returned by ResourceMgr
     * @param resourceId resource id used for error context
     * @since 0.1.16
     */
    private static void throwIfAddResourceFailed(Result<?> result, String resourceId) {
        if (!result.isError()) {
            return;
        }
        Object error = result.getError();
        if (error instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (error instanceof Exception exception) {
            throw ErrorHelper.buildError(StatusCode.RESOURCE_ADD_ERROR, null, null, exception,
                    Map.of("card", resourceId, "reason", String.valueOf(exception.getMessage())));
        }
        throw ErrorHelper.buildError(StatusCode.RESOURCE_ADD_ERROR, "card", resourceId, "reason",
                error != null ? String.valueOf(error) : "add resource failed");
    }

    /**
     * newOwnerToken.
     *
     * <p>Generates the instance-unique owner token used as the ownership
     * key for global resource registration.</p>
     *
     * @param card card used for the token prefix
     * @return the result
     * @since 0.1.16
     */
    private static String newOwnerToken(AgentCard card) {
        String agentId = card != null ? card.getId() : "deep_agent";
        return agentId + "#" + UUID.randomUUID();
    }

    /**
     * Re-tags an already-registered MCP server when configs match; otherwise fails fast.
     *
     * @param existing already-registered config
     * @param mcpConfig candidate config from DeepAgent config
     * @since 0.1.14
     */
    private void retagExistingPendingMcp(McpServerConfig existing, McpServerConfig mcpConfig) {
        if (!sameMcpServerConfig(existing, mcpConfig)) {
            throw ErrorHelper.buildError(StatusCode.RESOURCE_MCP_SERVER_ADD_ERROR, "server_config",
                    String.valueOf(mcpConfig), "reason",
                    "server_id '" + mcpConfig.getServerId()
                            + "' is already registered with a different config");
        }
        ensureResourceTagged(mcpConfig.getServerId(), card.getId(), mcpConfig);
        for (String toolId : Runner.resourceMgr().getMcpToolIds(mcpConfig.getServerId())) {
            ensureResourceTagged(toolId, card.getId(), mcpConfig);
        }
    }

    private void ensureResourceTagged(String resourceId, String tag, McpServerConfig mcpConfig) {
        com.openjiuwen.core.runner.resourcemanager.Result<?, ?> tagResult =
                Runner.resourceMgr().addResourceTag(resourceId, tag);
        if (tagResult.isError()) {
            Object error = tagResult.getError();
            if (error instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw ErrorHelper.buildError(StatusCode.RESOURCE_MCP_SERVER_ADD_ERROR, "server_config",
                    String.valueOf(mcpConfig), "reason",
                    error != null ? String.valueOf(error) : "add_resource_tag failed");
        }
    }

    /**
     * Pulls MCP servers already present in ResourceMgr into AbilityManager / registeredMcps.
     */
    private void syncMcpServersFromResourceMgr() {
        Set<String> seenServerNames = new HashSet<>();
        for (McpServerConfig already : registeredMcps) {
            if (already.getServerName() != null) {
                seenServerNames.add(already.getServerName());
            }
        }
        for (Object tag : List.of(card.getId(), ResourceManagerBase.GLOBAL)) {
            List<McpServerConfig> configs = Runner.resourceMgr().listMcpServers(tag);
            for (McpServerConfig mcpConfig : configs) {
                if (mcpConfig == null || mcpConfig.getServerName() == null || mcpConfig.getServerName().isBlank()) {
                    continue;
                }
                if (!seenServerNames.add(mcpConfig.getServerName())) {
                    continue;
                }
                if (agent.getAbilityManager().get(mcpConfig.getServerName()).isEmpty()) {
                    agent.getAbilityManager().add(mcpConfig);
                }
                if (!registeredMcps.contains(mcpConfig)) {
                    registeredMcps.add(mcpConfig);
                }
            }
        }
    }

    private static boolean sameMcpServerConfig(McpServerConfig left, McpServerConfig right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        return left.sameConnectionAs(right);
    }

    private void registerDeepRail(Object rail) {
        registeredRails.add(rail);
    }

    /**
     * registerHarnessTool.
     *
     * <p>Registers the tool globally with this instance's owner token
     * (idempotent: an equivalent existing entry is reused and claimed, a
     * conflicting definition fails fast) and adds the card to the agent's
     * ability manager.</p>
     *
     * @param tool tool
     * @since 0.1.7
     */
    public void registerHarnessTool(Tool tool) {
        if (tool == null) {
            return;
        }
        Result<ToolCard> result = Runner.resourceMgr().addTool(tool, card.getId(), ownerToken);
        throwIfAddResourceFailed(result, tool.getCard().getId());
        agent.getAbilityManager().add(tool.getCard());
        if (!registeredTools.contains(tool)) {
            registeredTools.add(tool);
        }
    }

    /**
     * unregisterHarnessTool.
     *
     * <p>Releases this instance's claim on the globally registered tool
     * entry; the entry is removed only when no other owner remains, so a
     * destroying instance cannot break another instance's tool
     * resolution. The model-visible binding is removed only if it still
     * points to this tool's resource ID; a different same-name binding is preserved.</p>
     *
     * @param tool tool
     * @since 0.1.7
     */
    public void unregisterHarnessTool(Tool tool) {
        if (tool == null) {
            return;
        }
        ToolCard current = agent.getAbilityManager().getTools().get(tool.getCard().getName());
        if (current != null && Objects.equals(current.getId(), tool.getCard().getId())) {
            agent.getAbilityManager().remove(tool.getCard().getName());
        }
        Runner.resourceMgr().removeToolOwnedBy(tool.getCard().getId(), ownerToken);
        registeredTools.remove(tool);
    }

    private void registerConfiguredTool(Object tool) {
        if (tool instanceof Tool toolInstance) {
            registerHarnessTool(toolInstance);
            return;
        }
        if (tool instanceof ToolCard card) {
            agent.getAbilityManager().add(card);
        }
        registeredTools.add(tool);
    }

    /**
     * Normalize invoke inputs (defensive copy).
     *
     * @param inputs raw inputs
     * @return normalized map (never null)
     */
    public Map<String, Object> normalizeInputs(Map<String, Object> inputs) {
        return inputs == null ? new LinkedHashMap<>() : new LinkedHashMap<>(inputs);
    }

    /**
     * Synchronous invoke (customer-compatible surface).
     *
     * <p>Blocks until completion. Prefer {@link #invokeAsync} when the caller needs to
     * {@link #steer} / {@link #followUp} while a task-loop round is still running.</p>
     *
     * @param inputs inputs
     * @return invoke result
     * @since 0.1.7
     */
    public Map<String, Object> invoke(Map<String, Object> inputs) {
        return joinSync(invokeAsync(inputs));
    }

    /**
     * Synchronous invoke with an explicit tenant context.
     *
     * @param inputs inputs
     * @param tenantCtx tenant context
     * @return invoke result
     * @since 0.1.7
     */
    public Map<String, Object> invoke(Map<String, Object> inputs, TenantContext tenantCtx) {
        return joinSync(invokeAsync(inputs, tenantCtx));
    }

    /**
     * Synchronous invoke with external session (interrupt/resume).
     *
     * @param inputs  inputs (query / conversation_id)
     * @param session external session, may be null
     * @return invoke result
     * @since 0.1.13
     */
    public Map<String, Object> invoke(Map<String, Object> inputs, AgentSessionApi session) {
        return joinSync(invokeAsync(inputs, session));
    }

    /**
     * Joins an invoke future on the synchronous surface, unwrapping
     * {@link CompletionException} so lifecycle rejections (destroyed
     * agent) surface as their original runtime exception.
     *
     * @param future future produced by the async invoke pipeline
     * @return the joined result
     * @since 0.1.16
     */
    private static <T> T joinSync(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException error) {
            if (error.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw error;
        }
    }

    /**
     * Non-blocking invoke (develop / Python async semantics).
     *
     * <p>Task-loop work runs on {@code INVOKE_EXECUTOR}; callers may
     * {@link #steer} / {@link #followUp} on the same session before the
     * future completes.</p>
     *
     * @param inputs inputs
     * @return future of the invoke result
     * @since 0.1.7
     */
    public CompletableFuture<Map<String, Object>> invokeAsync(Map<String, Object> inputs) {
        AgentSessionApi session = null;
        return invokeAsync(inputs, session);
    }

    /**
     * Non-blocking invoke with an explicit tenant context.
     *
     * @param inputs inputs
     * @param tenantCtx tenant context
     * @return future of the invoke result
     * @since 0.1.7
     */
    public CompletableFuture<Map<String, Object>> invokeAsync(Map<String, Object> inputs, TenantContext tenantCtx) {
        requireTenantContext(tenantCtx);
        return invokeAsyncInternal(inputs, null, tenantCtx);
    }

    /**
     * Non-blocking invoke with external session.
     *
     * @param inputs  inputs
     * @param session external session, may be null
     * @return future of the invoke result
     * @since 0.1.13
     */
    public CompletableFuture<Map<String, Object>> invokeAsync(Map<String, Object> inputs, AgentSessionApi session) {
        TenantContext ctx = sessionTenantContext(session);
        requireTenantContext(ctx);
        return invokeAsyncInternal(inputs, session, ctx);
    }

    private CompletableFuture<Map<String, Object>> invokeAsyncInternal(
            Map<String, Object> inputs,
            AgentSessionApi session,
            TenantContext tenantCtx
    ) {
        Map<String, Object> normalized = normalizeInputs(inputs);
        boolean runAsync = config != null && config.isEnableTaskLoop();
        invokeActive = true;
        Supplier<Map<String, Object>> work = () -> {
            try {
                if (tenantCtx != null && tenantCtx.isTenantAware()) {
                    TenantContextHolder.setCurrentTenant(tenantCtx);
                    bindTenantWorkspace(tenantCtx);
                }
                return invokeWithLifecycle(normalized, session);
            } finally {
                if (tenantCtx != null && tenantCtx.isTenantAware()) {
                    TenantContextHolder.clearCurrentTenant();
                    unbindTenantWorkspace();
                }
                invokeActive = false;
            }
        };
        if (runAsync) {
            try {
                return CompletableFuture.supplyAsync(work, INVOKE_EXECUTOR);
            } catch (RejectedExecutionException rejected) {
                invokeActive = false;
                return CompletableFuture.failedFuture(rejected);
            }
        }
        // The synchronous branch must surface failures through the future, exactly as the
        // supplyAsync branch above does. A fixed exception whitelist cannot cover a full inner
        // round (model, tools, rails), so catch the whole RuntimeException/Error range instead.
        try {
            return CompletableFuture.completedFuture(work.get());
        } catch (RuntimeException | Error ex) {
            invokeActive = false;
            return CompletableFuture.failedFuture(ex);
        }
    }

    private Map<String, Object> invokeWithLifecycle(Map<String, Object> inputs, AgentSessionApi session) {
        Map<String, Object> normalized = new LinkedHashMap<>(inputs);
        normalized.putIfAbsent("conversation_id", card.getName() + "_session");
        normalized.putIfAbsent("query", "");
        bindExecutionScope(normalized, session);
        return withDeepAgentInvokeLifecycle(normalized, () -> invokeInternal(normalized, session));
    }

    private Map<String, Object> withDeepAgentInvokeLifecycle(Map<String, Object> inputs,
                                                             Supplier<Map<String, Object>> body) {
        CallbackContext context = new CallbackContext(this, inputs);
        List<DeepAgentRail> rails = snapshotDeepAgentRails();
        for (DeepAgentRail rail : rails) {
            rail.beforeInvoke(context);
        }
        syncDynamicModelSelection(inputs, context);
        if (context.isRejected()) {
            Map<String, Object> rejected = new LinkedHashMap<>();
            rejected.put("type", "deep_agent_result");
            rejected.put("rejected", true);
            rejected.put("error", context.getRejectionMessage());
            rejected.put("inputs", inputs);
            fireAfterInvoke(rails, context);
            return rejected;
        }
        try {
            Map<String, Object> result = body.get();
            context.put("result", result);
            return result;
        } finally {
            fireAfterInvoke(rails, context);
        }
    }

    /**
     * Propagates outer-rail model selection into the invoke inputs map consumed by ReActAgent.
     *
     * @param inputs mutable invoke inputs
     * @param context deep-agent callback context after {@code beforeInvoke}
     */
    private static void syncDynamicModelSelection(Map<String, Object> inputs, CallbackContext context) {
        if (inputs == null || context == null) {
            return;
        }
        String modelId = context.getDynamicModelId();
        if (modelId == null || modelId.isBlank()) {
            Object fromValues = context.get("target_model_id");
            if (fromValues == null) {
                fromValues = context.get("dynamic_model_id");
            }
            if (fromValues == null) {
                fromValues = context.get("model_id");
            }
            modelId = fromValues instanceof String text ? text : null;
        }
        if (modelId == null || modelId.isBlank()) {
            return;
        }
        inputs.put("model_id", modelId);
        inputs.put("target_model_id", modelId);
        inputs.put("dynamic_model_id", modelId);
    }

    private List<DeepAgentRail> snapshotDeepAgentRails() {
        List<DeepAgentRail> rails = new ArrayList<>();
        for (Object rail : registeredRails) {
            if (rail instanceof DeepAgentRail typed) {
                rails.add(typed);
            }
        }
        return rails;
    }

    private static void fireAfterInvoke(List<DeepAgentRail> rails, CallbackContext context) {
        for (int i = rails.size() - 1; i >= 0; i--) {
            rails.get(i).afterInvoke(context);
        }
    }

    private Map<String, Object> invokeInternal(Map<String, Object> inputs, AgentSessionApi session) {
        ensureInitialized();
        Map<String, Object> normalized = new LinkedHashMap<>(inputs);
        normalized.putIfAbsent("conversation_id", card.getName() + "_session");
        normalized.putIfAbsent("query", "");
        // InteractiveInput resume bypasses the outer task loop (Python _is_resume_input).
        if (isResumeInput(normalized)) {
            return runSingleRoundInvoke(normalized, session);
        }
        if (config.isEnableTaskLoop()) {
            return invokeWithTaskLoop(normalized, session);
        }
        // Disabling the task loop degrades to a single inner round rather than doing nothing,
        // matching Python's _run_single_round_invoke fallback.
        return runSingleRoundInvoke(normalized, session);
    }

    private Map<String, Object> invokeWithTaskLoop(Map<String, Object> normalized, AgentSessionApi session) {
        DeepAgentSession effectiveSession = newEffectiveSession(normalized, session, null);
        applyEffectiveTenant(effectiveSession, session);
        if (session != null) {
            effectiveSession.copyPreRunState(session);
        }
        effectiveSession.preRun(normalized);
        if (session != null) {
            mergeSessionState(session, effectiveSession);
        }
        Map<String, Object> result = runTaskLoop(normalized, effectiveSession);
        effectiveSession.postRun();
        if (session != null) {
            replaceSessionState(effectiveSession, session);
            session.copyRunState(effectiveSession);
        }
        return result;
    }

    private static boolean isResumeInput(Map<String, Object> inputs) {
        return inputs != null && inputs.get("query") instanceof InteractiveInput;
    }

    private Map<String, Object> runSingleRoundInvoke(Map<String, Object> normalized, AgentSessionApi session) {
        Map<String, Object> effective = new LinkedHashMap<>();
        if (normalized != null) {
            effective.putAll(normalized);
        }
        effective.putIfAbsent("query", "");
        effective.putIfAbsent("conversation_id", session != null && session.getSessionId() != null
                ? session.getSessionId()
                : card.getName() + "_session");
        // Single-round calls bypass the task loop, so bind the loop steering queue explicitly:
        // steer() enqueues there, and without this binding the round would drain a fresh empty
        // queue and silently drop steered messages.
        effective.putIfAbsent("_steering_queue", loopController().getInteractionQueues().steering());
        Map<String, Object> raw = unwrapInvokeResult(invokeResumeRound(effective, session));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "deep_agent_result");
        result.put("agent_name", card.getName());
        result.put("mode", currentMode == null ? AgentMode.NORMAL.name().toLowerCase(Locale.ROOT)
                : currentMode.name().toLowerCase(Locale.ROOT));
        result.put("workspace", workspaceRootString());
        result.put("inputs", normalized);
        result.put("input", normalized);
        if (raw != null) {
            result.putAll(raw);
        }
        stripTrajectory(result);
        return result;
    }

    private Object invokeResumeRound(Map<String, Object> inputs, AgentSessionApi session) {
        if (session != null && session.isPreRunDone() && !session.isPostRunDone()) {
            return invokeReactAgent(inputs, session);
        }
        DeepAgentSession effectiveSession = newEffectiveSession(inputs, session, null);
        applyEffectiveTenant(effectiveSession, session);
        effectiveSession.copyPreRunState(session);
        effectiveSession.preRun(inputs);
        mergeSessionState(session, effectiveSession);
        Object result = invokeReactAgent(inputs, effectiveSession);
        effectiveSession.postRun();
        if (session != null) {
            replaceSessionState(effectiveSession, session);
            session.copyRunState(effectiveSession);
        }
        return result;
    }

    /**
     * Stream chunks (730 runtime; elements are typically Maps / OutputSchema).
     *
     * @param inputs inputs
     * @return chunk iterator
     */
    public java.util.Iterator<Object> stream(Map<String, Object> inputs) {
        return stream(inputs, List.of(StreamMode.OUTPUT));
    }

    /**
     * Develop-compatible typed stream view over {@link #stream(Map)}.
     *
     * @param inputs inputs
     * @return lazy map-chunk iterator (non-map chunks are wrapped under key {@code chunk})
     */
    public java.util.Iterator<Map<String, Object>> streamMaps(Map<String, Object> inputs) {
        java.util.Iterator<Object> raw = stream(inputs);
        return new java.util.Iterator<>() {
            @Override
            public boolean hasNext() {
                return raw.hasNext();
            }

            @Override
            public Map<String, Object> next() {
                Object chunk = raw.next();
                if (chunk instanceof Map<?, ?> map) {
                    Map<String, Object> normalized = new LinkedHashMap<>();
                    map.forEach((k, v) -> normalized.put(String.valueOf(k), v));
                    return normalized;
                }
                Map<String, Object> wrapper = new LinkedHashMap<>();
                wrapper.put("chunk", chunk);
                return wrapper;
            }
        };
    }

    /**
     * Stream with an explicit tenant context.
     *
     * @param inputs inputs
     * @param tenantCtx tenant context
     * @return iterator
     * @since 0.1.7
     */
    public java.util.Iterator<Object> stream(Map<String, Object> inputs, TenantContext tenantCtx) {
        requireTenantContext(tenantCtx);
        TenantContextHolder.setCurrentTenant(tenantCtx);
        try {
            bindTenantWorkspace(tenantCtx);
            return stream(inputs);
        } finally {
            TenantContextHolder.clearCurrentTenant();
            unbindTenantWorkspace();
        }
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public java.util.Iterator<Object> stream(Map<String, Object> inputs, List<StreamMode> streamModes) {
        String requestLevelSessionId = String.valueOf(inputs.getOrDefault("conversation_id",
                card.getName() + "_session"));
        AgentSessionApi session = new DeepAgentSession(
                requestLevelSessionId,
                null,
                card,
                streamModes == null || streamModes.isEmpty() ? List.of(StreamMode.OUTPUT) : streamModes
        );
        return stream(inputs, session, streamModes);
    }

    /**
     * Stream with stream modes and an explicit tenant context.
     *
     * @param inputs inputs
     * @param streamModes stream modes
     * @param tenantCtx tenant context
     * @return iterator
     * @since 0.1.7
     */
    public java.util.Iterator<Object> stream(Map<String, Object> inputs, List<StreamMode> streamModes,
                                             TenantContext tenantCtx) {
        requireTenantContext(tenantCtx);
        TenantContextHolder.setCurrentTenant(tenantCtx);
        try {
            bindTenantWorkspace(tenantCtx);
            return stream(inputs, streamModes);
        } finally {
            TenantContextHolder.clearCurrentTenant();
            unbindTenantWorkspace();
        }
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public java.util.Iterator<Object> stream(
            Map<String, Object> inputs,
            AgentSessionApi session,
            List<StreamMode> streamModes
    ) {
        TenantContext ctx = sessionTenantContext(session);
        requireTenantContext(ctx);
        if (ctx != null && ctx.isTenantAware()) {
            TenantContextHolder.setCurrentTenant(ctx);
            try {
                bindTenantWorkspace(ctx);
                return streamInternal(inputs, session, streamModes);
            } finally {
                TenantContextHolder.clearCurrentTenant();
                unbindTenantWorkspace();
            }
        }
        return streamInternal(inputs, session, streamModes);
    }

    private java.util.Iterator<Object> streamInternal(
            Map<String, Object> inputs,
            AgentSessionApi session,
            List<StreamMode> streamModes
    ) {
        ensureInitialized();
        // Align with Python DeepAgent.stream: drain enqueued harness configs before the query.
        drainPendingHarnessConfigs();
        Map<String, Object> normalized = new LinkedHashMap<>(inputs);
        normalized.putIfAbsent("conversation_id", card.getName() + "_session");
        normalized.putIfAbsent("query", "");
        boolean resumeInput = isResumeInput(normalized);
        if (config.isEnableTaskLoop() && !resumeInput) {
            normalized.put("_collect_inner_stream", true);
        }
        bindExecutionScope(normalized, session);
        DeepAgentSession effectiveSession = newEffectiveSession(normalized, session, streamModes);
        applyEffectiveTenant(effectiveSession, session);
        if (session != null) {
            effectiveSession.copyPreRunState(session);
        }
        effectiveSession.preRun(normalized);
        if (session != null) {
            mergeSessionState(session, effectiveSession);
        }
        StreamCheckpoint checkpoint = StreamCheckpoint.begin(effectiveSession).orElseThrow();
        if (config.isEnableTaskLoop() && !resumeInput) {
            effectiveSession.deferCompletionToTaskLoop();
            return streamTaskLoop(normalized, effectiveSession, session, checkpoint);
        }
        if (resumeInput) {
            return streamResume(normalized, effectiveSession, session, checkpoint);
        }
        return streamInvokeOnce(normalized, effectiveSession, session, checkpoint);
    }

    private java.util.Iterator<Object> streamTaskLoop(
            Map<String, Object> normalized,
            DeepAgentSession effectiveSession,
            AgentSessionApi session,
            StreamCheckpoint checkpoint
    ) {
        try {
            STREAM_EXECUTOR.execute(() -> runStreamTaskLoop(normalized, effectiveSession, session, checkpoint));
        } catch (RejectedExecutionException ex) {
            // 池满（线程 + 队列全占用）：写入流错误事件而不是挂死客户端，
            // 与 AbortPolicy 语义一致——单请求失败，池子保持健康。
            writeStreamError(effectiveSession, 0, ex);
            finishStreamSession(effectiveSession, session, checkpoint);
        }
        return StreamCheckpoint.ownedByProducer(effectiveSession.streamIterator());
    }

    private void runStreamTaskLoop(
            Map<String, Object> normalized,
            DeepAgentSession effectiveSession,
            AgentSessionApi session,
            StreamCheckpoint checkpoint
    ) {
        AtomicBoolean lastRoundForwardedAnswer = new AtomicBoolean();
        try {
            Map<String, Object> result = withDeepAgentInvokeLifecycle(
                    normalized,
                    () -> runTaskLoop(normalized, effectiveSession, lastRoundForwardedAnswer)
            );
            boolean isCompleted = isSuccessfulTaskLoopResult(result);
            if (isCompleted
                    && !loadState(effectiveSession).hasPendingFollowUps()
                    && !hasRemainingTasks(effectiveSession)) {
                effectiveSession.writeFinalResult(new ControllerOutputChunk(0,
                        ControllerOutputPayload.allTasksProcessed("All tasks have been successfully processed"), true));
            }
            if (!lastRoundForwardedAnswer.get() || !isCompleted || !"answer".equals(result.get("result_type"))) {
                writeTopLevelStreamResult(effectiveSession, 0, result, true);
            }
        } catch (Error error) {
            writeStreamError(effectiveSession, 0, error);
        } catch (BaseError | AgentInterrupt | CompletionException | IllegalArgumentException
                | IllegalStateException | UnsupportedOperationException | ClassCastException
                | NullPointerException | IndexOutOfBoundsException | NoSuchElementException
                | RejectedExecutionException | UncheckedIOException | SecurityException error) {
            if (StreamCheckpoint.failureOf(effectiveSession) == null) {
                writeStreamError(effectiveSession, 0, error);
            }
        } finally {
            finishStreamSession(effectiveSession, session, checkpoint);
        }
    }

    private java.util.Iterator<Object> streamInvokeOnce(
            Map<String, Object> normalized,
            DeepAgentSession effectiveSession,
            AgentSessionApi session,
            StreamCheckpoint checkpoint
    ) {
        try {
            Map<String, Object> result = invokeWithLifecycle(normalized, effectiveSession);
            writeTopLevelStreamResult(effectiveSession, 0, result, false);
        } catch (BaseError | AgentInterrupt | CompletionException | IllegalArgumentException | IllegalStateException
                | UnsupportedOperationException | ClassCastException | NullPointerException
                | IndexOutOfBoundsException | NoSuchElementException | RejectedExecutionException
                | UncheckedIOException | SecurityException ex) {
            writeStreamError(effectiveSession, 0, ex);
        } finally {
            finishStreamSession(effectiveSession, session, checkpoint);
        }
        return StreamCheckpoint.ownedByProducer(effectiveSession.streamIterator());
    }

    private java.util.Iterator<Object> streamResume(
            Map<String, Object> normalized,
            DeepAgentSession effectiveSession,
            AgentSessionApi session,
            StreamCheckpoint checkpoint
    ) {
        try {
            STREAM_EXECUTOR.execute(() -> runStreamResume(normalized, effectiveSession, session, checkpoint));
        } catch (RejectedExecutionException ex) {
            // Pool saturated: surface the error on the stream, then close it like streamTaskLoop.
            writeStreamError(effectiveSession, 0, ex);
            finishStreamSession(effectiveSession, session, checkpoint);
        }
        return StreamCheckpoint.ownedByProducer(effectiveSession.streamIterator());
    }

    private void runStreamResume(
            Map<String, Object> normalized,
            DeepAgentSession effectiveSession,
            AgentSessionApi session,
            StreamCheckpoint checkpoint
    ) {
        try {
            Map<String, Object> result = withDeepAgentInvokeLifecycle(normalized,
                    () -> runSingleRoundInvokeStreaming(normalized, effectiveSession, session));
            // Inner chunks (including a re-interrupt interaction) were forwarded while streaming,
            // but only on the ReActAgent branch; the synchronous fallback forwards nothing, so its
            // interrupt state must still be written at the top level.
            writeTopLevelStreamResult(effectiveSession, 0, result, reactAgent() instanceof ReActAgent);
        } catch (Error error) {
            writeStreamError(effectiveSession, 0, error);
        } catch (BaseError | AgentInterrupt | CompletionException | IllegalArgumentException
                | IllegalStateException | UnsupportedOperationException | ClassCastException
                | NullPointerException | IndexOutOfBoundsException | NoSuchElementException
                | RejectedExecutionException | UncheckedIOException | SecurityException error) {
            if (StreamCheckpoint.failureOf(effectiveSession) == null) {
                writeStreamError(effectiveSession, 0, error);
            }
        } finally {
            finishStreamSession(effectiveSession, session, checkpoint);
        }
    }

    private Map<String, Object> runSingleRoundInvokeStreaming(
            Map<String, Object> normalized,
            DeepAgentSession effectiveSession,
            AgentSessionApi session
    ) {
        if (!(reactAgent() instanceof ReActAgent)) {
            // Non-ReAct inner agents (test doubles) expose no streaming channel: keep the
            // synchronous resume semantics for them. Run against the effective session so the
            // finally-stage state copy-back matches the non-streaming resume path.
            return runSingleRoundInvoke(normalized, effectiveSession);
        }
        Map<String, Object> effective = new LinkedHashMap<>();
        if (normalized != null) {
            effective.putAll(normalized);
        }
        effective.putIfAbsent("query", "");
        effective.putIfAbsent("conversation_id", session != null && session.getSessionId() != null
                ? session.getSessionId()
                : card.getName() + "_session");
        // Resume bypasses the task loop, so bind the loop steering queue explicitly: steer()
        // enqueues there and the resumed round must drain the same queue.
        effective.putIfAbsent("_steering_queue", loopController().getInteractionQueues().steering());
        Map<String, Object> raw = unwrapInvokeResult(invokeInnerRoundStreaming(effective, effectiveSession));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "deep_agent_result");
        result.put("agent_name", card.getName());
        result.put("mode", currentMode == null ? AgentMode.NORMAL.name().toLowerCase(Locale.ROOT)
                : currentMode.name().toLowerCase(Locale.ROOT));
        result.put("workspace", workspaceRootString());
        result.put("inputs", normalized);
        result.put("input", normalized);
        if (raw != null) {
            result.putAll(raw);
        }
        stripTrajectory(result);
        return result;
    }

    private void writeStreamError(AgentSessionApi session, int index, Throwable error) {
        if (session == null || error == null) {
            return;
        }
        String output = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("output", output);
        payload.put("result_type", "error");
        if (error instanceof SessionBusyException) {
            // Retryable concurrency conflict: keep a machine-readable signal on the stream
            // error frame, mirroring the typed exception the invoke path surfaces.
            payload.put("error_type", "session_busy");
        }
        session.writeStream(new OutputSchema("error", index, payload));
    }

    private void finishStreamSession(DeepAgentSession effectiveSession, AgentSessionApi session,
                                     StreamCheckpoint checkpoint) {
        checkpoint.finish(() -> {
            if (session != null) {
                replaceSessionState(effectiveSession, session);
                session.copyRunState(effectiveSession);
            }
        });
    }

    /**
     * Requests abortion of every active task loop and inner streaming invocation.
     */
    public void requestAbort() {
        if (loopCoordinator != null) {
            loopCoordinator.requestAbort();
        }
        for (LoopCoordinator coordinator : sessionLoopCoordinators.values()) {
            coordinator.requestAbort();
        }
        for (AgentSessionApi innerSession : activeInnerStreamingSessions.values()) {
            ReActAgent.requestCancel(innerSession);
        }
    }

    /**
     * Abort the task loop and inner streaming invocation of a specific session.
     *
     * @param sessionId session id; blank values abort all sessions
     */
    public void requestAbort(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            requestAbort();
            return;
        }
        LoopCoordinator coordinator = sessionLoopCoordinators.get(sessionId);
        if (coordinator != null) {
            coordinator.requestAbort();
        }
        AgentSessionApi innerSession = activeInnerStreamingSessions.get(sessionId);
        if (innerSession != null) {
            ReActAgent.requestCancel(innerSession);
        }
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public void steer(String message) {
        steer(message, null);
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public void isFollowUp(String message) {
        isFollowUp(message, null);
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public void isFollowUp(String message, AgentSessionApi session) {
        if (message == null || message.isBlank()) {
            return;
        }
        TaskLoopController controller = loopController();
        if (controller == null) {
            return;
        }
        String sessionId = session != null && session.getSessionId() != null
                ? session.getSessionId()
                : TaskLoopController.DEFAULT_SESSION_ID;
        controller.enqueueFollowUp(sessionId, message);
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public void steer(String message, AgentSessionApi session) {
        if (message == null || message.isBlank()) {
            return;
        }
        TaskLoopController controller = loopController();
        if (controller == null) {
            return;
        }
        String sessionId = session != null && session.getSessionId() != null
                ? session.getSessionId()
                : TaskLoopController.DEFAULT_SESSION_ID;
        if (eventQueue == null || session == null || !activeTaskLoopSessions.contains(sessionId)) {
            controller.enqueueSteering(sessionId, message);
            return;
        }
        TaskInteractionEvent event = new TaskInteractionEvent(
                List.of(new DataFrame.TextDataFrame(message)),
                null
        );
        eventQueue.publishEvent(card.getId(), session, event);
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public Path ensurePlanFile(String conversationId) {
        Path workspaceRoot = workspaceRootPath();
        if (workspaceRoot == null) {
            throw new IllegalStateException("DeepAgent workspace is not configured");
        }
        String sessionId = conversationId != null && !conversationId.isBlank()
                ? conversationId
                : card.getName() + "_session";
        Path planDir = workspaceRoot.resolve(".plans");
        Path isResolved = planDir.resolve(sessionId + ".md").normalize();
        try {
            Files.createDirectories(planDir);
            if (!Files.exists(isResolved)) {
                Files.writeString(isResolved, "# Plan\n");
            }
            planFilePath = isResolved;
            return isResolved;
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("Failed to create plan file: " + ex.getMessage(), ex);
        }
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public Path getPlanFilePath() {
        return planFilePath;
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public Object run(Map<String, Object> inputs) {
        ensureInitialized();
        return Runner.runAgent(agent, inputs, null, null);
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public void fireAfterTaskIteration(TaskIterationContext ctx) {
        if (ctx == null) {
            return;
        }
        if (ctx.getAgent() == null) {
            ctx.setAgent(this);
        }
        Map<String, Object> values = new LinkedHashMap<>();
        if (ctx.getInputs() != null) {
            values.putAll(ctx.getInputs());
        }
        values.put("task", ctx.getTask());
        values.put("session", ctx.getSession());
        values.put("round", ctx.getRound());
        values.put("is_follow_up", ctx.isFollowUp());
        values.put("result", ctx.getResult());
        values.put("usage_metadata", ctx.getUsageMetadata());
        values.put("exception", ctx.getException());
        CallbackContext callbackContext = new CallbackContext(ctx.getAgent(), values);
        for (DeepAgentRail rail : getRails()) {
            rail.afterTaskIteration(callbackContext);
        }
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public DeepAgent createSubagent(String subagentType, String sessionId) {
        String normalized = subagentType != null ? subagentType.trim().toLowerCase(Locale.ROOT) : "";
        Object spec = findSubagentSpec(normalized);
        if (spec instanceof DeepAgent deepAgent) {
            return deepAgent;
        }
        if (spec instanceof SubAgentConfig subAgentConfig) {
            return instantiateConfiguredSubagent(subAgentConfig, normalized, sessionId);
        }
        if (spec instanceof com.openjiuwen.harness.schema.DeepAgentConfig.SubAgentConfig legacySpec) {
            return instantiateConfiguredSubagent(
                    DeepAgentConfigConverter.toRuntimeSubagent(legacySpec, normalized),
                    normalized,
                    sessionId
            );
        }
        throw new IllegalArgumentException("Unsupported subagent type: " + subagentType);
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public void setMode(AgentMode mode) {
        this.currentMode = mode;
    }

    /**
     * Auto-generated for codecheck compliance.
     */
    public void setSessionToolkit(Object sessionToolkit) {
        if (sessionToolkit == null || sessionToolkit instanceof SessionToolkit) {
            this.sessionToolkit = (SessionToolkit) sessionToolkit;
        } else {
            // Async subagent rail may pass SessionTools.SessionToolkit adapter; keep null runtime toolkit.
            this.sessionToolkit = null;
        }
    }

    private Object findSubagentSpec(String subagentType) {
        if (config.getSubagents() == null) {
            return nullValue();
        }
        for (Object item : config.getSubagents()) {
            if (item instanceof SubAgentConfig spec) {
                String name = spec.getAgentCard() != null ? spec.getAgentCard().getName() : null;
                if (matchesSubagentName(name, subagentType)) {
                    return spec;
                }
            }
            if (item instanceof com.openjiuwen.harness.schema.DeepAgentConfig.SubAgentConfig legacy) {
                String name = legacy.getName();
                if (matchesSubagentName(name, subagentType)) {
                    return legacy;
                }
            }
            if (item instanceof DeepAgent agent) {
                String name = agent.getCard() != null ? agent.getCard().getName() : null;
                if (matchesSubagentName(name, subagentType)) {
                    return agent;
                }
            }
        }
        return nullValue();
    }

    private boolean matchesSubagentName(String name, String requested) {
        if (name == null || requested == null) {
            return false;
        }
        if (name.equalsIgnoreCase(requested)) {
            return true;
        }
        return switch (requested) {
            case "code" -> "code_agent".equalsIgnoreCase(name);
            case "explore" -> "explore_agent".equalsIgnoreCase(name);
            case "plan" -> "plan_agent".equalsIgnoreCase(name);
            case "research" -> "research_agent".equalsIgnoreCase(name);
            case "verification" -> "verification_agent".equalsIgnoreCase(name);
            case "browser" -> "browser_agent".equalsIgnoreCase(name);
            default -> false;
        };
    }

    private DeepAgent instantiateConfiguredSubagent(SubAgentConfig spec, String normalizedType, String sessionId) {
        Workspace childWorkspace = resolveChildWorkspace(spec, sessionId);
        DeepAgentConfig childConfig = spec.toDeepAgentConfig();
        applyParentRuntimeFallbacks(childConfig, normalizedType);
        return HarnessFactory.createDeepAgent(spec.getAgentCard(), childConfig, childWorkspace);
    }

    private void applyParentRuntimeFallbacks(DeepAgentConfig childConfig) {
        applyParentRuntimeFallbacks(childConfig, null);
    }

    private void applyParentRuntimeFallbacks(DeepAgentConfig childConfig, String normalizedType) {
        if (childConfig == null || config == null) {
            return;
        }
        inheritParentTodoStorageDefaults(childConfig);
        if (childConfig.getModel() == null) {
            childConfig.setModel(config.getModel());
        }
        if (childConfig.getBackend() == null) {
            childConfig.setBackend(config.getBackend());
        }
        if (childConfig.getPromptMode() == null || childConfig.getPromptMode().isBlank()) {
            childConfig.setPromptMode(config.getPromptMode());
        }
        if (childConfig.getContextEngineConfig() == null) {
            childConfig.setContextEngineConfig(config.getContextEngineConfig());
        }
        // A dynamically created subagent runs under its own conversation id,
        // but it remains part of the parent's KVC-affinity lifecycle (Python
        // deep_agent.py passes kv_cache_affinity_config to every subagent);
        // without inheriting this switch the child ReActAgent never installs
        // the affinity hooks, so its requests omit agent_hint.
        if (!childConfig.isEnableKvCacheAffinity()) {
            childConfig.setEnableKvCacheAffinity(config.isEnableKvCacheAffinity());
        }
        // general-purpose inherits parent tools/mcps/skills when the child spec left them empty
        // (Python factory._inject_general_purpose_subagent).
        if (DeepAgentConfig.GENERAL_PURPOSE_AGENT_NAME.equals(normalizedType)) {
            if (childConfig.getTools() == null || childConfig.getTools().isEmpty()) {
                childConfig.setTools(config.getTools() == null ? List.of() : new ArrayList<>(config.getTools()));
            }
            if (childConfig.getMcps() == null || childConfig.getMcps().isEmpty()) {
                childConfig.setMcps(config.getMcps() == null ? List.of() : new ArrayList<>(config.getMcps()));
            }
            if (childConfig.getSkills() == null || childConfig.getSkills().isEmpty()) {
                childConfig.setSkills(config.getSkills() == null ? List.of() : new ArrayList<>(config.getSkills()));
            }
        }
    }

    private void inheritParentTodoStorageDefaults(DeepAgentConfig childConfig) {
        if (!CheckpointerRedisTodoStorageProvider.TYPE.equals(config.getTodoStorageType())) {
            return;
        }
        if (childConfig.isTodoStorageTypeExplicit()) {
            return;
        }
        Map<String, Object> childKvConfig = childConfig.getKvStoreConfig();
        if (childKvConfig != null && !childKvConfig.isEmpty()) {
            return;
        }
        childConfig.setTodoStorageType(config.getTodoStorageType());
        Map<String, Object> childTodoConfig = childConfig.getTodoStorageConfig();
        Map<String, Object> parentTodoConfig = config.getTodoStorageConfig();
        if ((childTodoConfig == null || childTodoConfig.isEmpty()) && parentTodoConfig != null) {
            childConfig.setTodoStorageConfig(new LinkedHashMap<>(parentTodoConfig));
        }
    }

    private Workspace resolveChildWorkspace(SubAgentConfig spec, String sessionId) {
        Path basePath;
        if (spec.getWorkspacePath() != null && !spec.getWorkspacePath().isBlank()) {
            basePath = Path.of(spec.getWorkspacePath());
        } else {
            Path root = workspaceRootPath();
            basePath = root != null ? root : Path.of(".");
        }
        Path childPath = sessionId != null && !sessionId.isBlank() ? basePath.resolve(sessionId) : basePath;
        String language = spec.getLanguage() != null && !spec.getLanguage().isBlank()
                ? spec.getLanguage()
                : (workspace != null ? workspace.getLanguage() : "cn");
        return new Workspace(childPath.toString(), language);
    }

    private void ensureTaskLoopRuntime() {
        if (loopCoordinator == null) {
            loopCoordinator = new LoopCoordinator(buildStopEvaluators());
        }
        if (loopController == null) {
            loopController = new TaskLoopController();
        }
        if (taskManager == null) {
            ControllerConfig controllerConfig = new ControllerConfig();
            controllerConfig.setScheduleInterval(0.1);
            // Align with 19c4f1fd (#66): raise concurrent task slots for multi-session outer loop.
            controllerConfig.setMaxConcurrentTasks(OpenJiuwenExecutors.defaultTaskConcurrency());
            taskManager = new TaskManager(controllerConfig);
            eventQueue = new EventQueue(controllerConfig);
            eventHandler = new TaskLoopEventHandler(this);
            // Share controller queues so steer/follow-up and inner-round _steering_queue are the same.
            eventHandler.setInteractionQueues(loopController.getInteractionQueues());
            eventHandler.setConfig(controllerConfig);
            eventHandler.setContextEngine(agent.getContextEngine());
            eventHandler.setAbilityManager(agent.getAbilityManager());
            eventHandler.setTaskManager(taskManager);
            taskScheduler = new TaskScheduler(
                    controllerConfig,
                    taskManager,
                    agent.getContextEngine(),
                    agent.getAbilityManager(),
                    eventQueue,
                    card
            );
            eventHandler.setTaskScheduler(taskScheduler);
            eventQueue.setEventHandler(eventHandler);
            eventQueue.start();
            taskScheduler.start();
        } else if (eventHandler != null) {
            eventHandler.setInteractionQueues(loopController.getInteractionQueues());
        }
        taskScheduler
                .getTaskExecutorRegistry()
                .addTaskExecutor(TaskLoopEventExecutor.DEEP_TASK_TYPE,
                        dependencies -> new CoreTaskLoopEventExecutor(dependencies, this, this::invokeInnerRound));
    }

    /**
     * Shut down the task loop runtime (TaskScheduler, EventQueue) if initialized.
     */
    public void shutdown() {
        if (taskScheduler != null) {
            taskScheduler.stop();
            taskScheduler = null;
        }
        if (eventQueue != null) {
            eventQueue.stop();
            eventQueue = null;
        }
        activeTaskLoopSessions.clear();
        sessionLoopCoordinators.clear();
        activeInnerStreamingSessions.clear();
        if (taskManager != null) {
            taskManager.clearState();
        }
    }

    private List<com.openjiuwen.harness.schema.StopConditionEvaluator> buildStopEvaluators() {
        List<com.openjiuwen.harness.schema.StopConditionEvaluator> evaluators = new ArrayList<>();
        isExplicitCompletionPolicy = taskCompletionRail != null && taskCompletionRail.hasCompletionPromise();
        completionPromiseEvaluator = taskCompletionRail != null
                ? new com.openjiuwen.harness.schema.CompletionPromiseEvaluator(taskCompletionRail.getCompletionPromise(),
                        taskCompletionRail.getRequiredConfirmations())
                : new com.openjiuwen.harness.schema.CompletionPromiseEvaluator("", 1);
        evaluators.add(completionPromiseEvaluator);
        Integer maxRounds = taskCompletionRail != null ? taskCompletionRail.getMaxRounds() : null;
        if (maxRounds != null && maxRounds > 0) {
            evaluators.add(new com.openjiuwen.harness.schema.MaxRoundsEvaluator(maxRounds));
        }
        Double timeoutSeconds = taskCompletionRail != null ? taskCompletionRail.getTimeout() : null;
        if (timeoutSeconds != null && timeoutSeconds > 0) {
            evaluators.add(new com.openjiuwen.harness.schema.TimeoutEvaluator(timeoutSeconds));
        } else if (config.getCompletionTimeout() != null && config.getCompletionTimeout() > 0) {
            evaluators.add(new com.openjiuwen.harness.schema.TimeoutEvaluator(config.getCompletionTimeout()));
        }
        if (taskCompletionRail != null) {
            evaluators.addAll(taskCompletionRail.getExtraEvaluators());
        }
        return evaluators;
    }

    private Map<String, Object> runTaskLoop(Map<String, Object> normalized, AgentSessionApi session) {
        return runTaskLoop(normalized, session, null);
    }

    private Map<String, Object> runTaskLoop(Map<String, Object> normalized, AgentSessionApi session,
            AtomicBoolean lastRoundForwardedAnswer) {
        ensureTaskLoopRuntime();
        LoopCoordinator coordinator = coordinatorForSession(session);
        coordinator.reset();
        loopCoordinator = coordinator;
        String sessionId = session != null
                ? session.getSessionId()
                : String.valueOf(normalized.getOrDefault("conversation_id", card.getName() + "_session"));
        TaskLoopRun run = new TaskLoopRun(normalized, session, sessionId, coordinator, lastRoundForwardedAnswer);
        int maxRounds = Math.max(1, config.getMaxIterations());

        startTaskLoopRuntime(session);
        bindStepCheckpointTrigger(session);
        try {
            while (coordinator.shouldContinue() && run.rounds.size() < maxRounds) {
                if (!runTaskLoopRound(run)) {
                    break;
                }
            }
        } finally {
            stopTaskLoopRuntime(session);
            // Keep loopCoordinator/loopController instances for abort/followUp between rounds.
        }
        return buildTaskLoopResult(normalized, run.rounds, coordinator);
    }

    private boolean runTaskLoopRound(TaskLoopRun run) {
        if (!run.rounds.isEmpty() && run.session != null) {
            run.session.publishCompletedRound();
        }
        Object roundQuery = prepareRoundQuery(run);
        Map<String, Object> roundResult = executeTaskLoopRound(run, roundQuery);
        if (shouldEndTaskLoop(run, roundResult)) {
            return false;
        }
        return advanceTaskLoop(run);
    }

    private Object prepareRoundQuery(TaskLoopRun run) {
        DeepAgentState loopState = loadState(run.session);
        loopState.addPendingFollowUps(loopController.drainFollowUp(run.sessionId));
        // First outer round always runs the invoke query; follow-ups apply from round 2+.
        if (!run.rounds.isEmpty() && loopState.hasPendingFollowUps()) {
            run.currentQuery = loopState.pollPendingFollowUp();
            run.isFollowUp = true;
        }
        saveState(run.session, loopState);
        if (taskCompletionRail != null && run.currentQuery instanceof String currentQueryText) {
            return taskCompletionRail.applyTaskInstruction(currentQueryText, run.isFollowUp);
        }
        return run.currentQuery;
    }

    private Map<String, Object> executeTaskLoopRound(TaskLoopRun run, Object roundQuery) {
        Map<String, Object> roundResult = new LinkedHashMap<>(executeCoreLoopRound(
                roundQuery,
                run.isFollowUp,
                run.session,
                Boolean.TRUE.equals(run.normalized.get("_collect_inner_stream")),
                run.normalized
        ));
        RuntimeException saveFailure = StreamCheckpoint.failureOf(run.session);
        if (saveFailure != null) {
            Throwables.throwIfUnchecked(saveFailure);
        }
        recordForwardedAnswer(roundResult, run.lastRoundForwardedAnswer);
        roundResult.put("query", run.currentQuery);
        if (!Objects.equals(roundQuery, run.currentQuery)) {
            roundResult.put("task_instruction_query", roundQuery);
        }
        roundResult.put("mode", currentMode.name().toLowerCase(Locale.ROOT));
        run.rounds.add(roundResult);

        run.coordinator.incrementIteration();
        run.coordinator.addTokenUsage(resolveTokenUsage(roundResult));
        run.coordinator.setLastResult(roundResult);
        recordTaskLoopStepBoundary(run.session, roundResult, "round-" + (run.rounds.size()));
        return roundResult;
    }

    // The pause request that could not be persisted is discarded and the loop continues with the
    // next round instead of ending with a paused shape that no resume can continue.
    private boolean shouldEndTaskLoop(TaskLoopRun run, Map<String, Object> roundResult) {
        Map<String, Object> pauseInfo = consumePauseIfRequested(run.session);
        if (pauseInfo != null && pauseTaskLoopAtBoundary(run.session, roundResult, pauseInfo)) {
            return true;
        }
        // The inner ReAct agent may have consumed the pause intent at its own iteration head (both
        // loops share the registry key); its paused round result must end the task loop.
        if (isInnerPausedRound(roundResult)) {
            pauseTaskLoopAtInnerBoundary(run.session, roundResult);
            return true;
        }
        if (isExplicitCompletionPolicy) {
            updateCompletionPromise(run.coordinator, roundResult);
            if (!run.coordinator.shouldContinue()) {
                return true;
            }
        }
        return run.coordinator.isAborted()
                || "interrupt".equals(String.valueOf(roundResult.get("result_type")));
    }

    private boolean advanceTaskLoop(TaskLoopRun run) {
        DeepAgentState loopState = loadState(run.session);
        loopState.addPendingFollowUps(loopController.drainFollowUp(run.sessionId));
        saveState(run.session, loopState);
        if (loopController.hasFollowUp() || loopState.hasPendingFollowUps()) {
            return true;
        }
        if (hasRemainingTasks(run.session)) {
            run.currentQuery = run.baseQuery;
            run.isFollowUp = false;
            return true;
        }
        return false;
    }

    private Map<String, Object> buildTaskLoopResult(Map<String, Object> normalized,
            List<Map<String, Object>> rounds, LoopCoordinator coordinator) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "deep_agent_result");
        result.put("agent_name", card.getName());
        result.put("mode", currentMode == null ? AgentMode.NORMAL.name().toLowerCase(Locale.ROOT)
                : currentMode.name().toLowerCase(Locale.ROOT));
        result.put("workspace", workspaceRootString());
        result.put("inputs", normalized);
        result.put("input", normalized);
        List<Map<String, Object>> summaries = roundSummaries(rounds);
        result.put("rounds", summaries);
        result.put("loop_state", coordinator.getState());
        if (!summaries.isEmpty()) {
            Map<String, Object> finalRound = rounds.get(rounds.size() - 1);
            result.put("final_result", summaries.get(summaries.size() - 1));
            copyIfPresent(finalRound, result, "output");
            copyIfPresent(finalRound, result, "result_type");
            copyIfPresent(finalRound, result, "failure");
            copyIfPresent(finalRound, result, "state");
            copyIfPresent(finalRound, result, "interrupt_ids");
            copyIfPresent(finalRound, result, "usage_metadata");
            copyIfPresent(finalRound, result, "usage");
            copyIfPresent(finalRound, result, "token_usage");
            copyIfPresent(finalRound, result, "total_tokens");
        }
        return result;
    }

    private void startTaskLoopRuntime(AgentSessionApi session) {
        if (session == null) {
            return;
        }
        String sessionId = session.getSessionId();
        if (!activeTaskLoopSessions.add(sessionId)) {
            throw new SessionBusyException(sessionId);
        }
        try {
            taskScheduler.getSessions().put(sessionId, session);
            eventQueue.subscribe(card.getId(), sessionId);
        } catch (BaseError | IllegalArgumentException | IllegalStateException | NullPointerException
                | UnsupportedOperationException error) {
            activeTaskLoopSessions.remove(sessionId);
            throw error;
        }
    }

    private void stopTaskLoopRuntime(AgentSessionApi session) {
        if (session == null) {
            return;
        }
        String sessionId = session.getSessionId();
        activeTaskLoopSessions.remove(sessionId);
        activeInnerStreamingSessions.remove(sessionId);
        pendingInnerStreamCancellations.remove(sessionId);
        eventQueue.unsubscribe(card.getId(), sessionId);
        taskScheduler.getSessions().remove(sessionId);
        if (sessionId != null && !TaskLoopController.DEFAULT_SESSION_ID.equals(sessionId)) {
            sessionLoopCoordinators.remove(sessionId);
            if (taskManager != null) {
                taskManager.removeTask(TaskFilter.bySessionId(sessionId));
            }
            if (agent != null) {
                agent.getAbilityManager().unregisterSessionTool(sessionId);
                // Release the per-session affinity window held by ReActAgent
                // (heap-leak fix) without touching the checkpointer store:
                // a session interrupted mid-round can still be resumed later,
                // so checkpoint release must not happen here.
                agent.releaseSessionRuntime(sessionId);
            }
            clearSessionTracer(session);
            if (loopController != null) {
                loopController.clearSession(sessionId);
            }
            if (eventHandler != null) {
                // Drop the session's round state so a later round of the same session
                // cannot be matched to a stale future, and state cannot leak across
                // sessions reusing the same handler.
                eventHandler.clearSessionRounds(sessionId);
            }
        }
    }

    private static void clearSessionTracer(AgentSessionApi session) {
        BaseSession inner = innerOf(session);
        if (inner == null) {
            return;
        }
        Object tracer = inner.tracer();
        if (tracer instanceof Tracer typed) {
            typed.clear();
        }
    }

    private LoopCoordinator coordinatorForSession(AgentSessionApi session) {
        String sessionId = session != null && session.getSessionId() != null
                ? session.getSessionId()
                : TaskLoopController.DEFAULT_SESSION_ID;
        return sessionLoopCoordinators.computeIfAbsent(
                sessionId,
                ignored -> new LoopCoordinator(buildStopEvaluators()));
    }

    private void updateCompletionPromise(LoopCoordinator coordinator, Map<String, Object> roundResult) {
        com.openjiuwen.harness.schema.CompletionPromiseEvaluator completion = coordinator != null
                ? coordinator.getCompletionPromiseEvaluator()
                : null;
        if (completion == null && completionPromiseEvaluator != null) {
            completion = completionPromiseEvaluator;
        }
        if (completion == null) {
            return;
        }
        if (!isExplicitCompletionPolicy || taskCompletionRail == null) {
            completion.notifyFulfilled("");
            return;
        }
        String matchedPromise = taskCompletionRail.extractMatchingPromise(roundResult);
        if (matchedPromise != null && !matchedPromise.isBlank()) {
            completion.notifyFulfilled(matchedPromise);
        } else {
            completion.notifyAbsent();
        }
    }

    private Map<String, Object> executeCoreLoopRound(Object query,
                                                     boolean isFollowUp,
                                                     AgentSessionApi session,
                                                     boolean isCollectInnerStream,
                                                     Map<String, Object> outerInputs) {
        InputEvent event = query instanceof String || query instanceof InputEvent
                ? InputEvent.fromUserInput(query)
                : InputEvent.fromUserInput(Map.of(
                        "query", query,
                        "query_payload", query
                ));
        int handlerRound = eventHandler.prepareRound(session.getSessionId(), isFollowUp);
        // Leave task_id unset so TaskLoopEventHandler can resolve it from TaskPlan (Python parity).
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("_handler_round_id", handlerRound);
        metadata.put("run_kind", isFollowUp ? "follow_up" : "outer_loop");
        metadata.put("is_follow_up", isFollowUp);
        metadata.put("loop_queues", loopController.getInteractionQueues(session.getSessionId()));
        if (isCollectInnerStream) {
            metadata.put("collect_inner_stream", true);
        }
        copyModelSelectionKeys(outerInputs, metadata);
        // Forward top-level invoke extras (e.g. model_id, llm_id) to ReActAgent's ctx.getExtra()
        Map<String, Object> invokeExtras = new LinkedHashMap<>();
        if (outerInputs != null) {
            for (Map.Entry<String, Object> entry : outerInputs.entrySet()) {
                String key = entry.getKey();
                if (!"query".equals(key) && !"conversation_id".equals(key)
                        && !"_collect_inner_stream".equals(key) && entry.getValue() != null) {
                    invokeExtras.put(key, entry.getValue());
                }
            }
        }
        if (!invokeExtras.isEmpty()) {
            metadata.put("_invoke_extras", invokeExtras);
        }
        event.setMetadata(metadata);
        eventQueue.publishEvent(card.getId(), session, event);
        return awaitRoundCompletion("round_" + handlerRound, session);
    }

    /**
     * Copies request-scoped model selection keys into task-loop event metadata so the
     * inner ReAct round can resolve {@code dynamicModelId} after the outer loop strips
     * the invoke map down to {@code query}.
     *
     * @param source outer invoke inputs; may be null
     * @param target metadata map to update
     */
    private static void copyModelSelectionKeys(Map<String, Object> source, Map<String, Object> target) {
        if (source == null || target == null) {
            return;
        }
        copyStringIfPresent(source, target, "model_id");
        copyStringIfPresent(source, target, "target_model_id");
        copyStringIfPresent(source, target, "dynamic_model_id");
    }

    private static void copyStringIfPresent(Map<String, Object> source, Map<String, Object> target, String key) {
        Object value = source.get(key);
        if (value instanceof String text && !text.isBlank()) {
            target.put(key, text);
        }
    }

    private Map<String, Object> awaitRoundCompletion(String taskId, AgentSessionApi session) {
        double timeoutSeconds = config.getCompletionTimeout() == null
                ? 600.0
                : Math.max(1.0, config.getCompletionTimeout());
        long timeoutMillis = (long) Math.ceil(timeoutSeconds * 1000.0);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        LoopCoordinator coordinator = coordinatorForSession(session);
        while (System.nanoTime() < deadline) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(Math.max(1L, deadline - System.nanoTime()));
            // Session-scoped wait: a session's retry loop must never observe another
            // session's round result (round state is isolated per session).
            double remainingSeconds = BigDecimal.valueOf(remainingMillis)
                    .divide(BigDecimal.valueOf(1000), 3, RoundingMode.HALF_UP)
                    .doubleValue();
            Map<String, Object> result = eventHandler.waitCompletion(remainingSeconds,
                    session.getSessionId());
            if (!"completion_timeout".equals(result.get("error"))) {
                return result;
            }
            if (coordinator.isAborted()) {
                return Map.of("status", "aborted", "task_id", taskId);
            }
        }
        AgentSessionApi innerSession = activeInnerStreamingSessions.get(session.getSessionId());
        if (innerSession != null) {
            pendingInnerStreamCancellations.add(session.getSessionId());
            ReActAgent.requestCancel(innerSession);
            // Cancellation is cooperative. Wait for this round's terminal event so
            // completed tools publish their results before the outer stream closes.
            eventHandler.waitCompletion(null, session.getSessionId());
        }
        return Map.of("error", "completion_timeout", "task_id", taskId);
    }

    private Map<String, Object> invokeInnerRound(Map<String, Object> inputs, AgentSessionApi session) {
        Map<String, Object> effectiveInputs = new LinkedHashMap<>();
        if (inputs != null) {
            effectiveInputs.putAll(inputs);
        }
        effectiveInputs.putIfAbsent("query", "");
        effectiveInputs.putIfAbsent("conversation_id", session != null && session.getSessionId() != null
                ? session.getSessionId()
                : card.getName() + "_session");

        boolean isCollectInnerStream = Boolean.TRUE.equals(effectiveInputs.get("collect_inner_stream"));
        Map<String, Object> rawResult = isCollectInnerStream
                ? invokeInnerRoundStreaming(effectiveInputs, session)
                : invokeInnerRoundOnce(effectiveInputs, session);
        return normalizeInnerRoundResult(rawResult, effectiveInputs);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> invokeInnerRoundOnce(Map<String, Object> effectiveInputs, AgentSessionApi session) {
        // task-loop runs on a separate thread; re-bind tenant from session for SkillUseRail/tools.
        TenantContext ctx = sessionTenantContext(session);
        if (ctx != null && ctx.isTenantAware()) {
            TenantContextHolder.setCurrentTenant(ctx);
            try {
                bindTenantWorkspace(ctx);
                return unwrapInvokeResult(invokeReactAgent(effectiveInputs, session));
            } finally {
                TenantContextHolder.clearCurrentTenant();
                unbindTenantWorkspace();
            }
        }
        return unwrapInvokeResult(invokeReactAgent(effectiveInputs, session));
    }

    private Object invokeReactAgent(Map<String, Object> effectiveInputs, AgentSessionApi session) {
        Object react = reactAgent();
        if (react instanceof ReActAgent reActAgent) {
            return reActAgent.invoke(effectiveInputs, session);
        }
        try {
            Method invoke = react.getClass().getMethod("invoke", Map.class, AgentSessionApi.class);
            invoke.setAccessible(true);
            Object result = invoke.invoke(react, effectiveInputs, session);
            if (result instanceof CompletableFuture<?> future) {
                return future.join();
            }
            if (result instanceof java.util.concurrent.CompletionStage<?> stage) {
                return stage.toCompletableFuture().join();
            }
            return result;
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Mock/react agent invoke failed: " + ex.getMessage(), ex);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> unwrapInvokeResult(Object result) {
        if (result instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("output", result);
        return wrapped;
    }

    private Map<String, Object> invokeInnerRoundStreaming(
            Map<String, Object> effectiveInputs,
            AgentSessionApi session
    ) {
        DeepAgentSession innerSession = new DeepAgentSession(
                String.valueOf(effectiveInputs.get("conversation_id")),
                sessionEnvs(session),
                card,
                List.of(StreamMode.OUTPUT)
        ).withExecutionScope(executionId(effectiveInputs));
        innerSession.forwardThroughOuterSession();
        TenantContext ctx = sessionTenantContext(session);
        if (ctx != null && ctx.isTenantAware()) {
            innerSession.withTenantContext(ctx);
        }
        innerSession.preRun(effectiveInputs);
        mergeSessionState(session, innerSession);
        if (ctx != null && ctx.isTenantAware()) {
            TenantContextHolder.setCurrentTenant(ctx);
            try {
                bindTenantWorkspace(ctx);
                return collectStreamToResult(effectiveInputs, innerSession, session);
            } finally {
                TenantContextHolder.clearCurrentTenant();
                unbindTenantWorkspace();
            }
        }
        return collectStreamToResult(effectiveInputs, innerSession, session);
    }

    private Map<String, Object> collectStreamToResult(
            Map<String, Object> effectiveInputs,
            AgentSessionApi innerSession,
            AgentSessionApi session
    ) {
        String sessionId = innerSession.getSessionId();
        activeInnerStreamingSessions.put(sessionId, innerSession);
        try {
            java.util.Iterator<Object> stream = agent.stream(effectiveInputs, innerSession, List.of(StreamMode.OUTPUT));
            cancelInnerStreamIfAborted(innerSession);
            List<Object> streamItems = new ArrayList<>();
            stream.forEachRemaining(chunk -> {
                streamItems.add(chunk);
                if (chunk instanceof OutputSchema outputSchema) {
                    forwardInnerOutput(session, outputSchema,
                            Boolean.TRUE.equals(effectiveInputs.get("collect_inner_stream"))
                                    || Boolean.TRUE.equals(effectiveInputs.get("_collect_inner_stream")));
                }
            });
            replaceSessionState(innerSession, session);
            Map<String, Object> result = new LinkedHashMap<>(extractFinalStreamResult(streamItems));
            List<Object> normalizedChunks = normalizeStreamChunks(streamItems);
            if (!normalizedChunks.isEmpty()) {
                result.put("stream_chunks", normalizedChunks);
            }
            result.put(INNER_ANSWER_FORWARDED_KEY, hasForwardedAnswer(streamItems));
            return result;
        } catch (BaseError failure) {
            if (StreamCheckpoint.isSaveFailure(failure)) {
                StreamCheckpoint.recordFailure(session, failure);
            }
            throw failure;
        } finally {
            activeInnerStreamingSessions.remove(sessionId, innerSession);
        }
    }

    /**
     * Forward inner output according to its delivery boundary.
     *
     * @param session destination session
     * @param output frame from the inner agent
     * @param isRound whether the answer belongs to a task loop round
     */
    private static void forwardInnerOutput(AgentSessionApi session, OutputSchema output, boolean isRound) {
        String type = output.getType();
        if ("llm_output".equals(type) || "llm_reasoning".equals(type)
                || "llm_usage".equals(type) || "model_retry".equals(type)
                || "tool_call".equals(type) || "tool_result".equals(type)) {
            session.writeProgress(output);
        } else if (isRound && "answer".equals(type)) {
            session.writeRoundResult(output);
        } else {
            session.writeFinalResult(output);
        }
    }

    // Whether this round already delivered its answer as a forwarded answer frame; the outer task
    // loop must not append the whole result package again when the last round did.
    private static boolean hasForwardedAnswer(List<Object> streamItems) {
        for (Object item : streamItems) {
            if (item instanceof OutputSchema schema && "answer".equals(schema.getType())) {
                return true;
            }
        }
        return false;
    }

    private void cancelInnerStreamIfAborted(AgentSessionApi innerSession) {
        LoopCoordinator coordinator = sessionLoopCoordinators.get(innerSession.getSessionId());
        if (coordinator != null && coordinator.isAborted()
                || pendingInnerStreamCancellations.remove(innerSession.getSessionId())) {
            ReActAgent.requestCancel(innerSession);
        }
    }

    @SuppressWarnings("unchecked")
    private void mergeSessionState(AgentSessionApi source, AgentSessionApi target) {
        if (source == null || target == null) {
            return;
        }
        BaseSession sourceInner = innerOf(source);
        BaseSession targetInner = innerOf(target);
        if (sourceInner == null || targetInner == null
                || sourceInner.state() == null || targetInner.state() == null) {
            return;
        }
        Map<String, Object> sourceState = sourceInner.state().getState();
        if (sourceState == null) {
            return;
        }
        Object global = sourceState.get(State.GLOBAL_STATE_KEY);
        if (global instanceof Map<?, ?> globalMap) {
            targetInner.state().updateGlobal((Map<String, Object>) globalMap);
        }
        Object agentState = sourceState.get(State.AGENT_STATE_KEY);
        if (agentState instanceof Map<?, ?> agentMap) {
            targetInner.state().update((Map<String, Object>) agentMap);
        }
    }

    /**
     * Replace an upstream session with the authoritative state produced by a
     * completed downstream execution, so stale keys are not left behind.
     */
    private void replaceSessionState(AgentSessionApi source, AgentSessionApi target) {
        if (source == null || target == null) {
            return;
        }
        BaseSession sourceInner = innerOf(source);
        BaseSession targetInner = innerOf(target);
        if (sourceInner == null || targetInner == null
                || sourceInner.state() == null || targetInner.state() == null) {
            return;
        }
        targetInner.state().setState(sourceInner.state().getState());
    }

    private static BaseSession innerOf(AgentSessionApi session) {
        if (session instanceof DeepAgentSession deepSession) {
            return deepSession.getInner();
        }
        if (session instanceof AgentSession agentSession) {
            return agentSession.getInner();
        }
        if (session instanceof AgentTeamSession teamSession) {
            return teamSession.getInner();
        }
        if (session instanceof AgentGroupSession groupSession) {
            return groupSession.getInner();
        }
        return null;
    }

    private static Map<String, Object> sessionEnvs(AgentSessionApi session) {
        if (session instanceof DeepAgentSession deepSession) {
            return deepSession.getEnvs();
        }
        if (session instanceof AgentSession agentSession) {
            return agentSession.getEnvs();
        }
        if (session instanceof AgentTeamSession teamSession) {
            return teamSession.getEnvs();
        }
        if (session instanceof AgentGroupSession groupSession) {
            return groupSession.getEnvs();
        }
        return null;
    }

    private DeepAgentSession newEffectiveSession(
            Map<String, Object> normalized,
            AgentSessionApi session,
            List<StreamMode> streamModes
    ) {
        String requestLevelSessionId = String.valueOf(normalized.get("conversation_id"));
        Map<String, Object> envs = sessionEnvs(session);
        if (streamModes == null) {
            return new DeepAgentSession(requestLevelSessionId, envs, card)
                    .withExecutionScope(executionId(normalized));
        }
        List<StreamMode> modes = streamModes.isEmpty() ? List.of(StreamMode.OUTPUT) : streamModes;
        return new DeepAgentSession(requestLevelSessionId, envs, card, modes)
                .withExecutionScope(executionId(normalized));
    }

    private static void bindExecutionScope(Map<String, Object> inputs, AgentSessionApi session) {
        if (session != null) {
            session.withExecutionScope(executionId(inputs));
        }
    }

    private static String executionId(Map<String, Object> inputs) {
        if (inputs == null || !inputs.containsKey("execution_id")) {
            return null;
        }
        Object value = inputs.get("execution_id");
        if (!(value instanceof String executionId) || executionId.isBlank()) {
            throw new IllegalArgumentException("execution_id must be a non-blank string");
        }
        return executionId;
    }

    private void applyEffectiveTenant(DeepAgentSession effectiveSession, AgentSessionApi session) {
        TenantContext effectiveCtx = sessionTenantContext(session);
        if (effectiveCtx == null || !effectiveCtx.isTenantAware()) {
            effectiveCtx = TenantContextHolder.getCurrentTenant();
        }
        if (effectiveCtx != null && effectiveCtx.isTenantAware()) {
            effectiveSession.withTenantContext(effectiveCtx);
        }
    }

    // ForceFinish may emit an output with an empty result type. Preserve its outer result package.
    private static boolean isSuccessfulTaskLoopResult(Map<String, Object> result) {
        if (result == null || result.containsKey("failure") || result.containsKey("error")) {
            return false;
        }
        Object type = result.get("result_type");
        boolean isForcedOutput = "".equals(type) && result.containsKey("output");
        if (!"answer".equals(type) && !isForcedOutput) {
            return false;
        }
        Object finalResult = result.get("final_result");
        return !(finalResult instanceof Map<?, ?> finalRound
                && (finalRound.containsKey("failure") || finalRound.containsKey("error")));
    }

    private void writeTopLevelStreamResult(AgentSessionApi session, int index, Map<String, Object> result,
            boolean isInteractionForwarded) {
        if (session == null) {
            return;
        }
        if (result != null && "interrupt".equals(String.valueOf(result.get("result_type")))
                && result.get("state") instanceof List<?> states) {
            if (isInteractionForwarded) {
                // The interaction chunk already went out with the forwarded inner stream;
                // writing it again would deliver the same interrupt twice.
                return;
            }
            for (Object state : states) {
                if (state instanceof OutputSchema outputSchema) {
                    session.writeStream(outputSchema);
                }
            }
            return;
        }
        String resultType = result != null && "cancelled".equals(String.valueOf(result.get("result_type")))
                ? "cancelled" : "answer";
        session.writeFinalResult(new OutputSchema("answer", index, Map.of(
                "output", result,
                "result_type", resultType
        )));
    }

    private Map<String, Object> normalizeInnerRoundResult(Map<String, Object> rawResult, Map<String, Object> inputs) {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> source = rawResult == null ? Map.of() : rawResult;
        String status = "cancelled".equals(String.valueOf(source.get("result_type"))) ? "cancelled" : "completed";
        result.put("status", status);
        result.put("round", resolveInnerRound(inputs));
        result.put("is_follow_up", Boolean.TRUE.equals(inputs.get("is_follow_up")));
        result.put("output", resolveOutput(source));
        copyIfPresent(source, result, "result_type");
        copyIfPresent(source, result, "failure");
        copyIfPresent(source, result, "interrupt_ids");
        copyIfPresent(source, result, "usage_metadata");
        copyIfPresent(source, result, "usage");
        copyIfPresent(source, result, "token_usage");
        copyIfPresent(source, result, "total_tokens");
        copyIfPresent(source, result, "state");
        copyIfPresent(source, result, "messages");
        copyIfPresent(source, result, "tool_calls");
        copyIfPresent(source, result, "stream_chunks");
        copyIfPresent(source, result, "streamChunks");
        copyIfPresent(source, result, "chunks");
        copyIfPresent(source, result, "inner_stream");
        copyIfPresent(source, result, INNER_ANSWER_FORWARDED_KEY);
        return result;
    }

    private int resolveInnerRound(Map<String, Object> inputs) {
        if (inputs != null && inputs.get("_handler_round_id") != null) {
            return intOrDefault(inputs.get("_handler_round_id"), 0);
        }
        String sessionId = string(inputs == null ? null : inputs.get("conversation_id"));
        return loopController != null ? loopController.getRoundCounter(sessionId) : 0;
    }

    private Object resolveOutput(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return "";
        }
        if (source.containsKey("output")) {
            return source.get("output");
        }
        if (source.containsKey("content")) {
            return source.get("content");
        }
        return source;
    }

    private Map<String, Object> extractFinalStreamResult(List<Object> streamItems) {
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("output", "");
        fallback.put("result_type", "answer");
        for (int i = streamItems.size() - 1; i >= 0; i--) {
            Object item = streamItems.get(i);
            if (item instanceof OutputSchema outputSchema) {
                if ("__interaction__".equals(outputSchema.getType())
                        || InterruptConstants.INTERACTION.equals(outputSchema.getType())) {
                    Map<String, Object> interrupt = new LinkedHashMap<>();
                    interrupt.put("output", "");
                    interrupt.put("result_type", "interrupt");
                    interrupt.put("state", List.of(outputSchema));
                    return interrupt;
                }
                Object payload = outputSchema.getPayload();
                if (payload instanceof Map<?, ?> payloadMap) {
                    Map<String, Object> normalized = castMap(payloadMap);
                    Object output = normalized.get("output");
                    if (output instanceof Map<?, ?> nestedMap) {
                        return castMap(nestedMap);
                    }
                    return normalized;
                }
            }
        }
        return fallback;
    }

    private List<Object> normalizeStreamChunks(List<Object> streamItems) {
        List<Object> normalized = new ArrayList<>();
        for (Object item : streamItems) {
            if (item instanceof OutputSchema outputSchema) {
                if ("__interaction__".equals(outputSchema.getType())
                        || InterruptConstants.INTERACTION.equals(outputSchema.getType())) {
                    normalized.add(outputSchema);
                    continue;
                }
                Object payload = outputSchema.getPayload();
                if (payload instanceof Map<?, ?> payloadMap) {
                    Map<String, Object> normalizedPayload = castMap(payloadMap);
                    if (!isTerminalAnswerEnvelope(normalizedPayload)) {
                        normalized.add("answer".equals(outputSchema.getType())
                                ? new CoreTaskLoopEventExecutor.AnswerPayload(normalizedPayload) : normalizedPayload);
                    }
                } else if (payload != null) {
                    normalized.add(payload);
                }
            } else if (item != null) {
                normalized.add(item);
            }
        }
        return normalized;
    }

    private boolean isTerminalAnswerEnvelope(Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return false;
        }
        if (!"answer".equals(String.valueOf(payload.get("result_type")))) {
            return false;
        }
        Object output = payload.get("output");
        if (!(output instanceof Map<?, ?> outputMap)) {
            return false;
        }
        return outputMap.containsKey("output") || outputMap.containsKey("content")
                || outputMap.containsKey("result_type") || outputMap.containsKey("usage_metadata");
    }

    private int resolveTokenUsage(Map<String, Object> roundResult) {
        UsageMetadata usageMetadata = TaskIterationContext.usageMetadataFrom(roundResult);
        if (usageMetadata != null) {
            return usageMetadata.getTotalTokens();
        }
        return 0;
    }

    private static Map<String, Object> castMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    private static void copyIfPresent(Map<String, Object> source, Map<String, Object> target, String key) {
        if (source != null && source.get(key) != null) {
            target.put(key, source.get(key));
        }
    }

    // Whether this round forwarded an inner answer frame: read for the outer stream decision and
    // removed right away so the marker never reaches rails, step boundaries or a result package.
    private static void recordForwardedAnswer(Map<String, Object> roundResult,
            AtomicBoolean lastRoundForwardedAnswer) {
        boolean hasForwardedAnswer = Boolean.TRUE.equals(roundResult.remove(INNER_ANSWER_FORWARDED_KEY));
        if (lastRoundForwardedAnswer != null) {
            lastRoundForwardedAnswer.set(hasForwardedAnswer);
        }
    }

    // The round result keeps its trajectory for the executor and the rails; the package that leaves
    // core carries only what callers and downstream judgements read.
    private static Map<String, Object> roundSummary(Map<String, Object> round) {
        Map<String, Object> summary = new LinkedHashMap<>(round);
        ROUND_TRAJECTORY_KEYS.forEach(summary::remove);
        return summary;
    }

    private static List<Map<String, Object>> roundSummaries(List<Map<String, Object>> rounds) {
        List<Map<String, Object>> summaries = new ArrayList<>(rounds.size());
        rounds.forEach(round -> summaries.add(roundSummary(round)));
        return summaries;
    }

    private static void stripTrajectory(Map<String, Object> result) {
        ROUND_TRAJECTORY_KEYS.forEach(result::remove);
    }
    private static <T> T nullValue() {
        return null;
    }

    private TenantContext sessionTenantContext(AgentSessionApi session) {
        return session == null ? null : session.getTenantContext();
    }

    private void requireTenantContext(TenantContext ctx) {
        if (!config.isEnableTenantIsolation()) {
            return;
        }
        TenantContext current = TenantContextHolder.getCurrentTenant();
        if (current != null && current.isTenantAware()) {
            return;
        }
        if (ctx == null || !ctx.isTenantAware()) {
            throw new IllegalStateException(
                    "Tenant isolation is enabled but no tenantId was provided. "
                            + "Either pass a valid TenantContext with non-empty tenantId, "
                            + "or disable enableTenantIsolation in DeepAgentConfig.");
        }
    }

    private void bindTenantWorkspace(TenantContext ctx) {
        if (!config.isEnableTenantIsolation()) {
            return;
        }
        if (ctx != null && ctx.isTenantAware()) {
            if (tieredWorkspaceManager != null) {
                tieredWorkspaceManager.initializeTenantSpace(ctx);
                WorkspaceResolution workspaceRes = tieredWorkspaceManager.resolve(ctx, WorkspaceType.WORKSPACE);
                Path tenantWorkspace = workspaceRes.getLocalPath();
                applyTenantCwd(tenantWorkspace.toString());
                workspaceResolver = new TenantWorkspaceResolver(
                        config.getTenantDataRoot() != null ? config.getTenantDataRoot() : config.getWorkspacePath(),
                        tieredWorkspaceManager.getNamespaceFactory());
            } else {
                String baseWorkspace = config.getTenantDataRoot() != null
                        ? config.getTenantDataRoot() : config.getWorkspacePath();
                workspaceResolver = new TenantWorkspaceResolver(baseWorkspace);
                Path tenantWorkspace = workspaceResolver.resolveWorkspaceRoot(ctx);
                workspaceResolver.initializeTenantSpace(ctx);
                applyTenantCwd(tenantWorkspace.toString());
            }
        }
    }

    private void applyTenantCwd(String tenantWorkspace) {
        Cwd.setWorkspace(tenantWorkspace);
        Cwd.setOriginalCwd(tenantWorkspace);
        Cwd.setTenantRoot(tenantWorkspace);
        CwdContext.setWorkspace(tenantWorkspace);
        CwdContext.setOriginalCwd(tenantWorkspace);
        CwdContext.setTenantRoot(tenantWorkspace);
    }

    private void unbindTenantWorkspace() {
        Cwd.clear();
        CwdContext.reset();
    }

    /**
     * destroy.
     *
     * <p>Per-task agents MUST fully release every process-global
     * registration they made. Before this fix destroy() only stopped the
     * tmp-file cleaner and cleared session maps, which leaked, per created
     * agent: one CallbackInfo set in the global callback framework per rail
     * callback, one task-scheduler thread plus its managed executor entry.</p>
     *
     * <p>Terminal one-shot: safe to call from any thread and idempotent,
     * but the agent MUST NOT be used afterwards. Destroy must only run
     * after all in-flight invocations completed — it stops the task loop
     * runtime, which would interrupt a concurrently running task. As a
     * defensive measure against contract violations, destroy
     * enters DESTROYED first and then waits for an in-flight
     * initialization to commit or roll back before running the destroy
     * sequence, so no registration lands after destroy. The wait is
     * deliberately unbounded: a bound with forced continuation would let
     * a stuck initialization register after destroy; a stuck
     * initialization therefore blocks destroy until it completes — the
     * init code is caller-supplied and bounded by the caller's own
     * timeouts.</p>
     *
     * @since 0.1.7
     */
    public void destroy() {
        if (!enterDestroyedAwaitingInFlightInit()) {
            return;
        }
        runDestructiveStep("tmpFileCleaner", this::stopTmpFileCleanerSafely);
        runDestructiveStep("rails", this::destroyRails);
        runDestructiveStep("tools", this::destroyTools);
        runDestructiveStep("taskLoopRuntime", this::destroyTaskLoopRuntime);
        runDestructiveStep("sessionState", this::clearInstanceSessionState);
        reportDestroyResidue();
    }

    /**
     * Runs one destroy step with per-step isolation: the
     * one-shot guard is already consumed, so every step must execute even
     * when an earlier one fails; the failure is captured via
     * {@link IsolatedActions} (rail/tool cleanup runs user code outside
     * core control), recorded, and reported at the end.
     *
     * @param step step name for logging and the residue report
     * @param action the destructive action to run
     * @since 0.1.16
     */
    private void runDestructiveStep(String step, Runnable action) {
        IsolatedActions.runIsolated(action).ifPresent(error -> {
            Loggers.AGENT.error("[destroy] step '{}' failed; continue", step, error);
            destroyStepFailures.add(step);
        });
    }

    private void stopTmpFileCleanerSafely() {
        if (tmpFileCleaner != null) {
            tmpFileCleaner.stop();
            tmpFileCleaner = null;
        }
    }

    private void clearInstanceSessionState() {
        // Release all per-session state eagerly to prevent retention in long-running scenarios.
        sessionLoopCoordinators.clear();
        if (agent != null) {
            agent.getAbilityManager().clearAllSessionTools();
        }
    }

    /**
     * Stop the per-agent task loop runtime: scheduler thread pool, event
     * queue, per-session loop states, and the loop controller session
     * registry.
     *
     * @since 0.1.15
     */
    private void destroyTaskLoopRuntime() {
        shutdown();
        if (loopController != null) {
            loopController.clearAllSessions();
        }
    }

    /**
     * Aggregated residue report: after a destroy with failed steps the
     * global registries may keep entries this instance registered, so the
     * failure surface stays visible and diagnosable instead of silent.
     *
     * @since 0.1.16
     */
    private void reportDestroyResidue() {
        if (!destroyStepFailures.isEmpty()) {
            Loggers.AGENT.error("[destroy] {} destroy step(s) failed; global residue may remain: {}",
                    destroyStepFailures.size(), String.join(", ", destroyStepFailures));
        }
    }

    /**
     * Enters the terminal DESTROYED state and waits for an in-flight
     * initialization to commit or roll back before the destroy sequence
     * runs (occupy-then-wait): no registration can land
     * after destroy, and the commit/rollback never overrides the
     * terminal state. An interrupt while waiting rolls the occupation
     * back to the pre-destroy state so a later destroy() can still run
     * the cleanup sequence instead of being locked out forever.
     *
     * @return true when this call owns the destroy sequence, false when
     *         destroy was already entered
     */
    private boolean enterDestroyedAwaitingInFlightInit() {
        lifecycleLock.lock();
        try {
            if (lifecycleState == LifecycleState.DESTROYED) {
                return false;
            }
            LifecycleState previousState = lifecycleState;
            lifecycleState = LifecycleState.DESTROYED;
            while (isInitInFlight) {
                try {
                    initDone.await();
                } catch (InterruptedException e) {
                    // G.CON.10: no interrupt restore; abort this wait with
                    // an IllegalStateException carrying the cause. The
                    // occupation is rolled back first: leaving DESTROYED
                    // set would make every later destroy() return early
                    // and permanently skip the cleanup sequence.
                    lifecycleState = previousState;
                    throw new IllegalStateException("interrupted while awaiting in-flight initialization", e);
                }
            }
            return true;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * Unregister every rail so the global callback framework stops retaining
     * this agent's callbacks. Covers both rails registered through
     * DeepAgent.ensureInitialized and business rails registered directly on
     * the inner BaseAgent. A failing rail uninit is logged and the loop
     * continues (per-rail isolation).
     *
     * @since 0.1.15
     */
    private void destroyRails() {
        for (Object rail : List.copyOf(registeredRails)) {
            if (rail instanceof DeepAgentRail deepAgentRail) {
                // Per-rail isolation: user rail code must not abort the
                // destroy sequence.
                IsolatedActions.runIsolated(() -> deepAgentRail.uninit((Object) this)).ifPresent(error -> {
                    Loggers.AGENT.error("[destroy-rails] deep rail '{}' uninit failed; continue",
                            rail.getClass().getName(), error);
                    destroyStepFailures.add("rails:" + rail.getClass().getSimpleName());
                });
            }
        }
        registeredRails.clear();
        railsBoundToAgent.clear();
        if (agent != null) {
            agent.getAgentCallbackManager().unregisterAllRails(agent).toCompletableFuture().join();
        }
    }

    /**
     * Unregister harness tools and release this instance's sys-operation
     * ownership from the global ResourceMgr so repeated create/destroy
     * cycles do not accumulate card entries.
     *
     * @since 0.1.15
     */
    private void destroyTools() {
        for (Object tool : List.copyOf(registeredTools)) {
            if (tool instanceof Tool toolInstance) {
                // Per-tool isolation: one failing release must not abort the
                // remaining tools.
                IsolatedActions.runIsolated(() -> unregisterHarnessTool(toolInstance)).ifPresent(error -> {
                    Loggers.AGENT.error("[destroy-tools] tool '{}' release failed; continue",
                            tool.getClass().getName(), error);
                    destroyStepFailures.add("tools:" + tool.getClass().getSimpleName());
                });
            }
        }
        registeredTools.clear();
        registeredMcps.clear();
        releaseSysOperationOwnership();
    }

    /**
     * Releases the ownership this instance claimed on the default
     * sys-operation at creation (card, bound tools, and tags are removed
     * only when no other owner remains, so shared instances survive).
     *
     * @since 0.1.16
     */
    private void releaseSysOperationOwnership() {
        Runner.resourceMgr().removeSysOperationOwnedBy(HarnessFactory.sysOperationId(card), ownerToken);
    }

    @Override
    public void close() {
        destroy();
    }

    public void setTieredWorkspaceManager(TieredWorkspaceManager manager) {
        this.tieredWorkspaceManager = manager;
    }

    /**
     * initTieredWorkspaceManager.
     *
     * @since 0.1.7
     */

    public DeepAgentConfig deepConfig() {
        return config;
    }

    public Object reactAgent() {
        return reactAgentOverride != null ? reactAgentOverride : (Object) agent;
    }

    public void setReactAgent(Object reactAgent, boolean initialized) {
        this.reactAgentOverride = reactAgent;
        if (reactAgent instanceof ReActAgent ra) {
            this.agent = ra;
        }
        this.lifecycleState = initialized ? LifecycleState.INITIALIZED : this.lifecycleState;
    }

    public AbilityManager getAbilityManager() {
        return agent == null ? null : agent.getAbilityManager();
    }

    public LoopCoordinator loopCoordinator() {
        if (loopCoordinator == null) {
            if (config != null && config.isEnableTaskLoop()) {
                ensureTaskLoopRuntime();
            } else {
                loopCoordinator = new LoopCoordinator(buildStopEvaluators());
            }
        }
        return loopCoordinator;
    }

    public TaskLoopController loopController() {
        if (loopController == null) {
            if (config != null && config.isEnableTaskLoop()) {
                ensureTaskLoopRuntime();
            } else {
                loopController = new TaskLoopController();
            }
        }
        return loopController;
    }

    /**
     * SysOperation visible to rails (typed config value or test override Object).
     *
     * @return sys operation object, may be null
     */
    public Object getSysOperation() {
        if (railSysOperation != null) {
            return railSysOperation;
        }
        return config == null ? null : config.getSysOperation();
    }

    public TaskLoopEventHandler eventHandler() {
        return getEventHandler();
    }

    public boolean isInvokeActive() {
        return invokeActive;
    }

    public boolean isAutoInvokeScheduled() {
        return autoInvokeScheduled;
    }

    public void setAutoInvokeScheduled(boolean value) {
        this.autoInvokeScheduled = value;
    }

    public void configure(com.openjiuwen.harness.schema.DeepAgentConfig legacy) {
        DeepAgentConfigConverter.applyLegacy(config, legacy);
        syncWorkspaceFromLegacy(legacy);
        if (legacy != null) {
            railSysOperation = legacy.getSysOperation();
        }
        applyAutoRailsFromConfig();
        if (config.getTools() != null) {
            for (Object tool : config.getTools()) {
                registerConfiguredTool(tool);
            }
        }
        if (config.getRails() != null) {
            for (Object rail : config.getRails()) {
                if (rail instanceof DeepAgentRail deepAgentRail) {
                    addRail(deepAgentRail);
                } else if (rail != null) {
                    registerDeepRail(rail);
                    try {
                        Method init = rail.getClass().getMethod("init", DeepAgent.class);
                        init.invoke(rail, this);
                    } catch (ReflectiveOperationException ignored) {
                        // no deep-agent init
                    }
                }
                if (rail instanceof TaskCompletionRail completionRail) {
                    taskCompletionRail = completionRail;
                }
            }
        }
        if (config.isEnableTaskLoop()) {
            ensureTaskLoopRuntime();
        }
        lifecycleState = LifecycleState.INITIALIZED;
    }

    private void syncWorkspaceFromLegacy(com.openjiuwen.harness.schema.DeepAgentConfig legacy) {
        if (legacy == null) {
            return;
        }
        if (legacy.getWorkspace() == null) {
            if (legacy.isAutoCreateWorkspace()) {
                String language = config.getLanguage() == null ? "cn" : config.getLanguage();
                this.workspace = new Workspace(DeepAgentConfig.DEFAULT_WORKSPACE_PATH, language);
                config.setWorkspacePath(DeepAgentConfig.DEFAULT_WORKSPACE_PATH);
            } else {
                // Explicit null + autoCreateWorkspace=false (Python None) — no workspace sections.
                this.workspace = null;
                config.setWorkspacePath(null);
            }
            return;
        }
        if (legacy.getWorkspace() instanceof Workspace typed) {
            this.workspace = typed;
            config.setWorkspacePath(typed.root().toString());
            return;
        }
        String path = config.getWorkspacePath();
        if (path != null && !path.isBlank() && (workspace == null || !path.equals(workspace.root().toString()))) {
            this.workspace = new Workspace(path, config.getLanguage() == null ? "cn" : config.getLanguage());
        }
    }

    private void applyAutoRailsFromConfig() {
        List<Object> rails = config.getRails();
        if (rails == null) {
            rails = new ArrayList<>();
            config.setRails(rails);
        }
        if (config.isEnableTaskPlanning() && !containsRailType(rails, TaskPlanningRail.class)) {
            rails.add(new TaskPlanningRail());
        }
        if (config.isEnableTaskLoop() && !containsRailType(rails, TaskCompletionRail.class)) {
            rails.add(new TaskCompletionRail());
        }
        boolean hasRemoteSkills = config.getRemoteSkillRepositories() != null
                && !config.getRemoteSkillRepositories().isEmpty();
        boolean hasSkills = hasRemoteSkills
                || (config.getSkillDirectories() != null && !config.getSkillDirectories().isEmpty())
                || (config.getSkills() != null && !config.getSkills().isEmpty())
                || config.isEnableSkillDiscovery();
        if (hasSkills && !containsSkillUseRail(rails)) {
            List<String> dirs = config.getSkillDirectories() != null && !config.getSkillDirectories().isEmpty()
                    ? config.getSkillDirectories()
                    : (config.getSkills() == null ? List.of() : config.getSkills());
            rails.add(new SkillUseRail(
                    dirs,
                    config.getSkillMode() == null || config.getSkillMode().isBlank()
                            ? SkillUseRail.SKILL_MODE_AUTO_LIST
                            : config.getSkillMode()
            ));
        }
        if (config.getSubagents() != null && !config.getSubagents().isEmpty()) {
            if (config.isEnableAsyncSubagent()) {
                if (!containsRailType(rails, SessionRail.class)) {
                    rails.add(new SessionRail());
                }
            } else if (!containsRailType(rails, SubagentRail.class)) {
                rails.add(new SubagentRail());
            }
        }
    }

    private static boolean containsRailType(List<Object> rails, Class<?> railType) {
        if (rails == null || railType == null) {
            return false;
        }
        for (Object rail : rails) {
            if (railType.isInstance(rail)) {
                return true;
            }
        }
        return false;
    }

    public void registerTool(Tool tool) {
        registerHarnessTool(tool);
    }

    public void unregisterTool(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return;
        }
        Tool matched = null;
        for (Object item : registeredTools) {
            if (item instanceof Tool tool && tool.getCard() != null && toolName.equals(tool.getCard().getName())) {
                matched = tool;
                break;
            }
        }
        if (matched != null) {
            unregisterHarnessTool(matched);
        } else if (agent != null) {
            agent.getAbilityManager().remove(toolName);
        }
    }

    public void addRail(DeepAgentRail rail) {
        if (rail == null || registeredRails.contains(rail)) {
            return;
        }
        rail.init(this);
        registeredRails.add(rail);
        bindDeepAgentRailToAgent(rail);
    }

    private void bindDeepAgentRailToAgent(DeepAgentRail rail) {
        if (agent == null || rail == null || !railsBoundToAgent.add(rail)) {
            return;
        }
        agent.registerRail(rail).toCompletableFuture().join();
    }

    private void unbindDeepAgentRailFromAgent(DeepAgentRail rail) {
        if (rail == null || !railsBoundToAgent.remove(rail) || agent == null) {
            return;
        }
        agent.unregisterRail(rail).toCompletableFuture().join();
    }

    private Path workspaceRootPath() {
        return workspace == null ? null : workspace.root();
    }

    private String workspaceRootString() {
        Path root = workspaceRootPath();
        return root == null ? "" : root.toString();
    }

    private static boolean containsSkillUseRail(List<Object> rails) {
        return containsRailType(rails, SkillUseRail.class);
    }

    public List<DeepAgentRail> findRailsByType(Class<? extends DeepAgentRail> railType) {
        if (railType == null) {
            return List.of();
        }
        List<DeepAgentRail> matched = new ArrayList<>();
        for (Object rail : registeredRails) {
            if (railType.isInstance(rail)) {
                matched.add(railType.cast(rail));
            }
        }
        return matched;
    }

    public int stripRailsByType(Class<? extends DeepAgentRail> railType) {
        List<DeepAgentRail> removed = findRailsByType(railType);
        for (DeepAgentRail rail : removed) {
            unbindDeepAgentRailFromAgent(rail);
            rail.uninit((Object) this);
            registeredRails.remove(rail);
        }
        return removed.size();
    }

    public CompletableFuture<Void> registerRail(DeepAgentRail rail) {
        addRail(rail);
        return CompletableFuture.completedFuture(null);
    }

    public CompletableFuture<Void> unregisterRail(DeepAgentRail rail) {
        if (registeredRails.remove(rail) && rail != null) {
            unbindDeepAgentRailFromAgent(rail);
            rail.uninit((Object) this);
        }
        return CompletableFuture.completedFuture(null);
    }

    public List<DeepAgentRail> getRails() {
        List<DeepAgentRail> rails = new ArrayList<>();
        for (Object rail : registeredRails) {
            if (rail instanceof DeepAgentRail typed) {
                rails.add(typed);
            }
        }
        return rails;
    }

    public Map<String, Tool> getTools() {
        Map<String, Tool> tools = new LinkedHashMap<>();
        for (Object item : registeredTools) {
            if (item instanceof Tool tool && tool.getCard() != null) {
                tools.put(tool.getCard().getName(), tool);
            }
        }
        return tools;
    }

    /**
     * Returns the raw list of registered tool instances (harness tools, MCP
     * adapters and configured tools), in registration order.
     *
     * @since 0.1.15
     */
    public List<Object> getRegisteredTools() {
        return List.copyOf(registeredTools);
    }

    /**
     * Returns the list of MCP server configs registered on this instance.
     *
     * @since 0.1.15
     */
    public List<McpServerConfig> getRegisteredMcps() {
        return List.copyOf(registeredMcps);
    }

    /**
     * Returns the failure labels recorded during the last destroy sequence.
     *
     * @since 0.1.15
     */
    public List<String> getDestroyStepFailures() {
        return List.copyOf(destroyStepFailures);
    }

    public Map<String, Object> getSubagents() {
        Map<String, Object> result = new LinkedHashMap<>();
        if (config.getSubagents() == null) {
            return result;
        }
        for (Object item : config.getSubagents()) {
            String name = null;
            if (item instanceof SubAgentConfig spec && spec.getAgentCard() != null) {
                name = spec.getAgentCard().getName();
            } else if (item instanceof com.openjiuwen.harness.schema.DeepAgentConfig.SubAgentConfig legacy) {
                name = legacy.getName();
            } else if (item instanceof DeepAgent child && child.getCard() != null) {
                name = child.getCard().getName();
            }
            if (name == null || name.isBlank()) {
                name = "subagent-" + result.size();
            }
            result.put(name, item);
        }
        return result;
    }

    public void enqueueHarnessConfig(String configPath) {
        pendingHarnessConfigs.add(configPath == null ? "" : configPath);
    }

    public List<String> getPendingHarnessConfigs() {
        return new ArrayList<>(pendingHarnessConfigs);
    }

    /**
     * Hot-load rails / tools / skill dirs declared by a harness_config.yaml.
     *
     * @param configPath path to harness_config.yaml
     * @return human-readable resource labels ({@code rail:}, {@code tool:}, {@code skill_dir:})
     */
    public List<String> loadHarnessConfig(String configPath) {
        removePendingHarnessConfig(configPath);
        return doLoadHarnessConfig(configPath);
    }

    /**
     * Unload resources declared by a harness config file (re-parse YAML, develop-fast path).
     *
     * <p>Missing config file returns an empty list (Python {@code unload_harness_config} semantics).</p>
     *
     * @param configPath path originally passed to {@link #loadHarnessConfig(String)}
     * @return unloaded resource descriptors
     */
    public List<String> unloadHarnessConfig(String configPath) {
        if (configPath == null || configPath.isBlank()) {
            return List.of();
        }
        Path configPathObj = Path.of(configPath).toAbsolutePath().normalize();
        if (!Files.exists(configPathObj)) {
            return List.of();
        }
        ResolvedHarnessConfig resolved = HarnessConfigLoader.load(configPathObj);
        HarnessConfig.ResourcesSchema resources = resourcesOf(resolved);
        if (resources == null) {
            return List.of();
        }
        List<String> unloaded = new ArrayList<>();
        RuntimeExtensionArtifact runtimeExt = runtimeExtensionArtifactForConfig(configPathObj, resources);
        unloadRails(resources, runtimeExt, unloaded);
        unloadTools(resources, runtimeExt, unloaded);
        unloadSkillDirs(configPathObj, resources, runtimeExt, unloaded);
        return unloaded;
    }

    /**
     * Load any enqueued harness configs (Python {@code _drain_pending_harness_configs}).
     *
     * <p>Called from {@code stream}; failures are logged and skipped so one bad config
     * does not block the query.</p>
     */
    private void drainPendingHarnessConfigs() {
        while (!pendingHarnessConfigs.isEmpty()) {
            String path = pendingHarnessConfigs.remove(0);
            try {
                List<String> loaded = doLoadHarnessConfig(path);
                LOGGER.log(Level.INFO, "Auto-loaded harness config {0}: {1}", new Object[] {path, loaded});
            } catch (BaseError | IllegalArgumentException | IllegalStateException | NullPointerException
                    | ClassCastException | UnsupportedOperationException | UncheckedIOException
                    | SecurityException | IndexOutOfBoundsException ex) {
                LOGGER.log(Level.WARNING, "Failed to load harness config: " + path, ex);
            }
        }
    }

    private List<String> doLoadHarnessConfig(String configPath) {
        if (configPath == null || configPath.isBlank()) {
            return List.of();
        }
        Path configPathObj = Path.of(configPath).toAbsolutePath().normalize();
        ResolvedHarnessConfig resolved = HarnessConfigLoader.load(configPathObj);
        HarnessConfig.ResourcesSchema resources = resourcesOf(resolved);
        if (resources == null) {
            return List.of();
        }
        List<String> loaded = new ArrayList<>();
        RuntimeExtensionArtifact runtimeExt = runtimeExtensionArtifactForConfig(configPathObj, resources);
        loadRails(resources, runtimeExt, loaded);
        loadTools(resources, runtimeExt, loaded);
        loadSkillDirs(configPathObj, resources, runtimeExt, loaded);
        return loaded;
    }

    private void removePendingHarnessConfig(String configPath) {
        if (configPath == null) {
            pendingHarnessConfigs.remove("");
            return;
        }
        pendingHarnessConfigs.remove(configPath);
        String absolute;
        try {
            absolute = Path.of(configPath).toAbsolutePath().normalize().toString();
        } catch (IllegalArgumentException | NullPointerException ignored) {
            return;
        }
        pendingHarnessConfigs.removeIf(pending -> {
            if (pending == null || pending.isBlank()) {
                return false;
            }
            try {
                return Path.of(pending).toAbsolutePath().normalize().toString().equals(absolute);
            } catch (IllegalArgumentException | NullPointerException ignored) {
                return false;
            }
        });
    }

    private void loadRails(
            HarnessConfig.ResourcesSchema resources,
            RuntimeExtensionArtifact runtimeExt,
            List<String> loaded
    ) {
        if (!hasItems(resources.getRails())) {
            return;
        }
        List<DeepAgentRail> resolvedRails = new ArrayList<>();
        if (runtimeExt != null) {
            for (Class<?> railClass : RuntimeExtensionLoader.loadRuntimeRails(runtimeExt, runtimeExtensionSessionId())) {
                resolvedRails.add(instantiateRail(railClass));
            }
        } else {
            resolvedRails.addAll(HarnessConfigBuilder.resolveRails(resources));
            if (resolvedRails.isEmpty()) {
                for (HarnessConfig.RailResourceSchema spec : resources.getRails()) {
                    Class<?> railType = classFromSpec(spec.getModule(), spec.getClassName());
                    if (railType != null) {
                        resolvedRails.add(instantiateRail(railType));
                    }
                }
            }
        }
        for (DeepAgentRail rail : resolvedRails) {
            registerRail(rail).join();
            loaded.add("rail:" + rail.getClass().getSimpleName());
        }
    }

    private void loadTools(
            HarnessConfig.ResourcesSchema resources,
            RuntimeExtensionArtifact runtimeExt,
            List<String> loaded
    ) {
        if (!hasItems(resources.getTools())) {
            return;
        }
        List<Tool> resolvedTools = new ArrayList<>();
        if (runtimeExt != null) {
            for (Class<?> toolClass : RuntimeExtensionLoader.loadRuntimeTools(runtimeExt, runtimeExtensionSessionId())) {
                resolvedTools.add(instantiateTool(toolClass));
            }
        } else {
            resolvedTools.addAll(HarnessConfigBuilder.resolveTools(resources));
            if (resolvedTools.isEmpty()) {
                for (HarnessConfig.ToolResourceSchema spec : resources.getTools()) {
                    Class<?> toolType = classFromSpec(spec.getModule(), spec.getClassName());
                    if (toolType != null) {
                        resolvedTools.add(instantiateTool(toolType));
                    }
                }
            }
        }
        for (Tool tool : resolvedTools) {
            registerTool(tool);
            loaded.add("tool:" + tool.getClass().getSimpleName());
        }
    }

    private void loadSkillDirs(
            Path configPath,
            HarnessConfig.ResourcesSchema resources,
            RuntimeExtensionArtifact runtimeExt,
            List<String> loaded
    ) {
        List<String> skillDirs = resolveSkillDirs(configPath, resources, runtimeExt);
        if (skillDirs.isEmpty()) {
            return;
        }
        SkillUseRail existingRail = findFirstSkillUseRail();
        if (existingRail != null) {
            existingRail.prependSkillDirs(skillDirs);
            existingRail.reloadSkills();
        } else {
            String mode = resources.getSkills() == null || resources.getSkills().getMode() == null
                    ? SkillUseRail.SKILL_MODE_ALL
                    : resources.getSkills().getMode();
            SkillUseRail newRail = new SkillUseRail(skillDirs, mode);
            registerRail(newRail).join();
            newRail.reloadSkills();
        }
        skillDirs.forEach(skillDir -> loaded.add("skill_dir:" + skillDir));
    }

    private void unloadRails(
            HarnessConfig.ResourcesSchema resources,
            RuntimeExtensionArtifact runtimeExt,
            List<String> unloaded
    ) {
        if (!hasItems(resources.getRails())) {
            return;
        }
        Set<Class<?>> railTypes = new LinkedHashSet<>();
        if (runtimeExt != null) {
            railTypes.addAll(RuntimeExtensionLoader.loadRuntimeRails(runtimeExt, runtimeExtensionSessionId()));
        } else {
            for (HarnessConfig.RailResourceSchema spec : resources.getRails()) {
                Class<?> railType = classFromSpec(spec.getModule(), spec.getClassName());
                if (railType != null) {
                    railTypes.add(railType);
                }
            }
        }
        for (DeepAgentRail rail : new ArrayList<>(getRails())) {
            if (railTypes.contains(rail.getClass())) {
                unregisterRail(rail).join();
                unloaded.add("rail:" + rail.getClass().getSimpleName());
            }
        }
    }

    private void unloadTools(
            HarnessConfig.ResourcesSchema resources,
            RuntimeExtensionArtifact runtimeExt,
            List<String> unloaded
    ) {
        if (!hasItems(resources.getTools())) {
            return;
        }
        List<Tool> resolvedTools = new ArrayList<>();
        if (runtimeExt != null) {
            for (Class<?> toolClass : RuntimeExtensionLoader.loadRuntimeTools(runtimeExt, runtimeExtensionSessionId())) {
                resolvedTools.add(instantiateTool(toolClass));
            }
        } else {
            resolvedTools.addAll(HarnessConfigBuilder.resolveTools(resources));
            if (resolvedTools.isEmpty()) {
                for (HarnessConfig.ToolResourceSchema spec : resources.getTools()) {
                    Class<?> toolType = classFromSpec(spec.getModule(), spec.getClassName());
                    if (toolType != null) {
                        resolvedTools.add(instantiateTool(toolType));
                    }
                }
            }
        }
        for (Tool tool : resolvedTools) {
            if (tool.getCard() == null) {
                continue;
            }
            unloaded.add("tool_id:" + tool.getCard().getId());
            unregisterTool(tool.getCard().getName());
            unloaded.add("tool:" + tool.getCard().getName());
        }
    }

    private void unloadSkillDirs(
            Path configPath,
            HarnessConfig.ResourcesSchema resources,
            RuntimeExtensionArtifact runtimeExt,
            List<String> unloaded
    ) {
        List<String> skillDirs = resolveSkillDirs(configPath, resources, runtimeExt);
        if (skillDirs.isEmpty()) {
            return;
        }
        SkillUseRail existingRail = findFirstSkillUseRail();
        if (existingRail != null) {
            existingRail.removeSkillDirs(skillDirs);
            existingRail.reloadSkills();
        }
        skillDirs.forEach(skillDir -> unloaded.add("skill_dir:" + skillDir));
    }

    private List<String> resolveSkillDirs(
            Path configPath,
            HarnessConfig.ResourcesSchema resources,
            RuntimeExtensionArtifact runtimeExt
    ) {
        if (resources.getSkills() == null || resources.getSkills().getDirs() == null
                || resources.getSkills().getDirs().isEmpty()) {
            return List.of();
        }
        if (runtimeExt != null) {
            return RuntimeExtensionLoader.loadRuntimeSkillDirs(runtimeExt);
        }
        Path sourceDir = configPath.getParent();
        if (sourceDir == null) {
            return List.of();
        }
        return resources.getSkills().getDirs().stream()
                .map(dir -> sourceDir.resolve(dir).toAbsolutePath().normalize().toString())
                .toList();
    }

    /**
     * Initializes skill discovery if needed and prepares the Rail.
     *
     * @return completion when the Rail can use the selected skills
     */
    public CompletionStage<Void> prepareSkillsAsync() {
        return prepareRemoteSkills(false);
    }

    /**
     * Checks and installs remote changes at an application-controlled idle point.
     *
     * @return completion after the Rail adopts the updated selection
     */
    public CompletionStage<Void> refreshSkillsAsync() {
        return prepareRemoteSkills(true);
    }

    /**
     * Installs prepared skills in the authorized sandbox.
     *
     * @param target concrete sandbox authorized by the application
     * @return completion after target files are verified
     */
    public CompletionStage<Void> ensureSkillsInstalledAsync(SkillSandboxTarget target) {
        return CompletableFuture.completedStage(null).thenCompose(ignored -> {
            ensureInitialized();
            SkillUseRail rail = findFirstSkillUseRail();
            return rail == null ? CompletableFuture.failedStage(new IllegalStateException("No skill Rail configured"))
                    : rail.ensureSkillsInstalledAsync(target);
        });
    }

    private CompletionStage<Void> prepareRemoteSkills(boolean shouldRefresh) {
        return CompletableFuture.completedStage(null).thenCompose(ignored -> {
            ensureInitialized();
            SkillUseRail rail = findFirstSkillUseRail();
            return rail == null ? CompletableFuture.completedStage(null) : rail.prepareRemoteSkills(shouldRefresh);
        });
    }

    /**
     * Looks up the Skill sandbox operation for the current session.
     *
     * @return the operation when a Skill Rail has an authorized, installed target
     */
    public Optional<SysOperation> currentSkillSandboxOperation() {
        return Optional.ofNullable(findFirstSkillUseRail()).flatMap(SkillUseRail::currentSandboxOperation);
    }

    private SkillUseRail findFirstSkillUseRail() {
        for (DeepAgentRail rail : getRails()) {
            if (rail instanceof SkillUseRail skillUseRail) {
                return skillUseRail;
            }
        }
        return null;
    }

    private RuntimeExtensionArtifact runtimeExtensionArtifactForConfig(
            Path configPath,
            HarnessConfig.ResourcesSchema resources
    ) {
        if (configPath.getParent() == null) {
            return null;
        }
        String extensionName = configPath.getParent().getFileName().toString();
        String prefix = "openjiuwen.extensions.harness." + extensionName;
        boolean hasRuntimeModule = false;
        if (resources.getRails() != null) {
            for (HarnessConfig.RailResourceSchema spec : resources.getRails()) {
                if (isRuntimePackageSpec(spec.getType(), spec.getModule(), prefix)) {
                    hasRuntimeModule = true;
                    break;
                }
            }
        }
        if (!hasRuntimeModule && resources.getTools() != null) {
            for (HarnessConfig.ToolResourceSchema spec : resources.getTools()) {
                if (isRuntimePackageSpec(spec.getType(), spec.getModule(), prefix)) {
                    hasRuntimeModule = true;
                    break;
                }
            }
        }
        if (!hasRuntimeModule) {
            return null;
        }
        return RuntimeExtensionArtifact.builder()
                .extensionName(extensionName)
                .runtimePath(configPath.getParent().toString())
                .configPath(configPath.toString())
                .build();
    }

    private String runtimeExtensionSessionId() {
        if (card != null && card.getId() != null && !card.getId().isBlank()) {
            return card.getId();
        }
        if (card != null && card.getName() != null && !card.getName().isBlank()) {
            return card.getName();
        }
        return "deep_agent";
    }

    private static HarnessConfig.ResourcesSchema resourcesOf(ResolvedHarnessConfig resolved) {
        return resolved == null || resolved.getConfig() == null ? null : resolved.getConfig().getResources();
    }

    private static boolean isRuntimePackageSpec(String type, String module, String prefix) {
        return "package".equals(type) && module != null
                && (module.equals(prefix) || module.startsWith(prefix + "."));
    }

    private static boolean hasItems(List<?> items) {
        return items != null && !items.isEmpty();
    }

    private static DeepAgentRail instantiateRail(Class<?> railClass) {
        Object instance = instantiate(railClass);
        if (instance instanceof DeepAgentRail rail) {
            return rail;
        }
        throw new IllegalArgumentException("Runtime rail is not a DeepAgentRail: " + railClass.getName());
    }

    private static Tool instantiateTool(Class<?> toolClass) {
        Object instance = instantiate(toolClass);
        if (instance instanceof Tool tool) {
            return tool;
        }
        throw new IllegalArgumentException("Runtime tool is not a Tool: " + toolClass.getName());
    }

    private static Object instantiate(Class<?> type) {
        try {
            Constructor<?> constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (ReflectiveOperationException exception) {
            throw new IllegalArgumentException("Failed to instantiate runtime resource: " + type.getName(), exception);
        }
    }

    private static Class<?> classFromSpec(String module, String className) {
        if (className == null || className.isBlank()) {
            return null;
        }
        List<String> candidates = className.contains(".") || className.contains("$")
                ? List.of(className)
                : List.of(module == null || module.isBlank() ? className : module + "." + className, className);
        for (String candidate : candidates) {
            if (!candidate.startsWith("com.openjiuwen.")) {
                continue;
            }
            try {
                return Class.forName(candidate);
            } catch (ClassNotFoundException ignored) {
                // Try the next candidate.
            }
        }
        return null;
    }


    public java.util.Iterator<Object> stream(Map<String, Object> inputs, AgentSessionApi session) {
        return stream(inputs, session, List.of(StreamMode.OUTPUT));
    }

    public DeepAgentState loadState(Object session) {
        if (!(session instanceof AgentSessionApi agentSession)) {
            return new DeepAgentState();
        }
        Object data = agentSession.getState(DeepAgentState.SESSION_STATE_KEY);
        if (data instanceof Map<?, ?> map) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            map.forEach((key, value) -> normalized.put(String.valueOf(key), value));
            return DeepAgentState.fromSessionMap(normalized);
        }
        return new DeepAgentState();
    }

    private boolean hasRemainingTasks(AgentSessionApi session) {
        DeepAgentState state = loadState(session);
        return state.getTaskPlan() != null && state.getTaskPlan().getNextTask() != null;
    }

    public void saveState(Object session, DeepAgentState state) {
        if (!(session instanceof AgentSessionApi agentSession)) {
            return;
        }
        DeepAgentState target = Objects.requireNonNullElseGet(state, DeepAgentState::new);
        agentSession.updateState(Map.of(DeepAgentState.SESSION_STATE_KEY, target.toSessionMap()));
    }

    /**
     * Re-bind the step checkpoint trigger with the session's checkpointer and
     * a journal over the persistence store, so task-loop round (PHASE)
     * boundaries persist and audit instead of no-opping. The policy comes
     * from this agent's config and is propagated to the inner ReActAgent at
     * configure time, keeping one knob for both agents.
     *
     * @param session task-loop session, may be null
     */
    private void bindStepCheckpointTrigger(AgentSessionApi session) {
        BaseSession baseSession = taskLoopBaseSession(session);
        Checkpointer checkpointer = baseSession != null && baseSession.checkpointer() instanceof Checkpointer typed
                ? typed
                : null;
        StepJournal journal = null;
        if (checkpointer instanceof PersistenceCheckpointer persistence) {
            journal = new KvStepJournal(persistence.kvStore());
        }
        StepCheckpointPolicy effectivePolicy = config.getStepCheckpointPolicy();
        stepCheckpointTrigger = new StepCheckpointTrigger(checkpointer, journal, effectivePolicy);
        if (checkpointer != null && baseSession != null) {
            StepCursor last = checkpointer.lastCompletedStep(baseSession);
            if (last != null) {
                stepCheckpointTrigger.seedSeq(last.getSeq());
            }
            // Pause evidence left by a previous process holds a seq beyond
            // the resume point; seeding past it keeps the next pauseNow above
            // the stale-seq guard instead of being silently rejected.
            StepCursor lastPaused = checkpointer.lastPausedStep(baseSession);
            if (lastPaused != null) {
                stepCheckpointTrigger.seedSeq(lastPaused.getSeq());
            }
        }
    }

    /**
     * Record one successful DeepAgent task-loop round boundary: cancelled
     * rounds are skipped, interrupt stays RUNNING (awaiting resume), error
     * becomes FAILED (evidence record, never a resume point), and anything
     * else is COMPLETED; the trigger handles policy, cursor persistence, and
     * audit.
     *
     * @param session loop session, may be null to no-op
     * @param roundResult result map of the finished round
     * @param stepName round label used in the cursor and journal
     */
    private void recordTaskLoopStepBoundary(AgentSessionApi session, Map<String, Object> roundResult,
                                            String stepName) {
        Object resultType = roundResult == null ? null : roundResult.get("result_type");
        if (session == null || "cancelled".equals(String.valueOf(resultType))) {
            return;
        }
        boolean hasInterrupt = "interrupt".equals(String.valueOf(resultType));
        // Task-failed rounds resolve with only an "error" key (no result_type),
        // so the error evidence must be derived from both shapes.
        boolean hasError = "error".equals(String.valueOf(resultType))
                || (roundResult != null && roundResult.containsKey("error"));
        StepStatus status = hasInterrupt ? StepStatus.RUNNING : hasError ? StepStatus.FAILED : StepStatus.COMPLETED;
        BaseSession baseSession = taskLoopBaseSession(session);
        if (baseSession == null) {
            return;
        }
        stepCheckpointTrigger.stepCompleted(baseSession, null, null,
                new StepBoundary("PHASE", stepName, status, 0L));
    }

    /**
     * Consumes the pending pause intent of the task-loop session, if any.
     *
     * @param session loop session carrying the pause intent
     * @return the consumed pause metadata, or null when no pause was requested
     */
    private static Map<String, Object> consumePauseIfRequested(AgentSessionApi session) {
        if (session == null) {
            return null;
        }
        return PauseRequestRegistry.consumePauseRequest(session.getSessionId());
    }

    /**
     * Persists the user-pause boundary at the finished round: the PAUSED step
     * cursor and the pause metadata flush through the checkpoint save path on
     * top of the just-completed round state. A round without its own outcomStepCheckpointRecoveryServicee
     * (answer) is marked {@code paused} so the task loop result carries the
     * pause outcome; a round that already ended as {@code interrupt} or
     * {@code error} keeps that shape and records the pause through
     * {@code pause_info} alone, so the outcome evidence stays visible.
     *
     * @param session loop session being paused
     * @param roundResult result map of the finished round, mutated in place
     * @param pauseInfo consumed pause metadata (operator, reason), may be null
     * @return true when the pause evidence was persisted and the round result
     *         carries the pause outcome; false when the cursor could not be
     *         persisted, leaving the round result in its own shape so no
     *         resume will be attempted
     */
    private boolean pauseTaskLoopAtBoundary(AgentSessionApi session, Map<String, Object> roundResult,
                                            Map<String, Object> pauseInfo) {
        BaseSession baseSession = taskLoopBaseSession(session);
        boolean isPausePersisted = stepCheckpointTrigger.pauseNow(baseSession, "PHASE", "user-pause", pauseInfo);
        if (!isPausePersisted) {
            Loggers.AGENT.warning("User pause requested but the paused cursor could not be persisted for session {};"
                    + " the round result keeps its own shape so no resume will be attempted",
                    session == null ? null : session.getSessionId());
            return false;
        }
        if (roundResult != null) {
            // A round that already carries its own outcome (interrupt, error)
            // keeps that shape: overwriting result_type/output would erase the
            // evidence the caller and the resume flow need, so the pause is
            // recorded through pause_info alone. Any other round is marked
            // paused so the task-loop result carries the pause outcome.
            Object roundOutcome = roundResult.get("result_type");
            boolean hasOwnOutcome = "interrupt".equals(String.valueOf(roundOutcome))
                    || "error".equals(String.valueOf(roundOutcome))
                    || roundResult.containsKey("error");
            if (hasOwnOutcome) {
                if (pauseInfo != null && !pauseInfo.isEmpty()) {
                    roundResult.putIfAbsent("pause_info", pauseInfo);
                }
            } else {
                roundResult.put("result_type", "paused");
                roundResult.put("output", "Paused by user request");
                if (pauseInfo != null && !pauseInfo.isEmpty()) {
                    roundResult.put("pause_info", pauseInfo);
                }
            }
        }
        return true;
    }

    /**
     * Whether the finished round was paused by the inner ReAct agent: the
     * inner loop consumed the pause intent at its iteration head and ended
     * with the paused result shape.
     *
     * @param roundResult result map of the finished round, may be null
     * @return true when the round carries the inner paused outcome
     */
    private static boolean isInnerPausedRound(Map<String, Object> roundResult) {
        return roundResult != null && "paused".equals(String.valueOf(roundResult.get("result_type")));
    }

    /**
     * Ends the task loop on a round the inner agent already paused: the PAUSED
     * cursor and pause metadata are already persisted by the inner loop, so
     * only the round result is normalized to carry the pause outcome.
     *
     * @param session loop session paused by the inner agent
     * @param roundResult result map of the inner paused round, mutated in place
     */
    private void pauseTaskLoopAtInnerBoundary(AgentSessionApi session, Map<String, Object> roundResult) {
        if (roundResult != null && !roundResult.containsKey("pause_info")) {
            roundResult.put("pause_info", Map.of("source", "inner-agent"));
        }
    }

    /**
     * Unwrap the task-loop session to the internal {@link BaseSession} the
     * checkpointer step entry points expect. The task loop runs over either
     * the public {@link AgentSession} facade or the harness
     * {@link DeepAgentSession} wrapper; both expose the internal kernel.
     *
     * @param session task-loop session, may be null
     * @return the internal session, or null when unavailable
     */
    private static BaseSession taskLoopBaseSession(AgentSessionApi session) {
        if (session instanceof AgentSession typedSession) {
            return typedSession.getInner();
        }
        if (session instanceof DeepAgentSession deepSession) {
            return deepSession.getInner();
        }
        if (session instanceof BaseSession baseSession) {
            return baseSession;
        }
        return null;
    }

    public void clearState(Object session, boolean clearPersisted) {
        if (loopCoordinator != null) {
            loopCoordinator.reset();
        }
        if (clearPersisted && session instanceof AgentSessionApi agentSession) {
            Map<String, Object> cleared = new LinkedHashMap<>();
            cleared.put(DeepAgentState.SESSION_STATE_KEY, null);
            agentSession.updateState(cleared);
        }
    }

    public void clearState(Object session) {
        clearState(session, false);
    }

    public void switchMode(Object session, AgentMode mode) {
        DeepAgentState state = loadState(session);
        state.getPlanMode().setMode(mode == null ? AgentMode.NORMAL.value() : mode.value());
        saveState(session, state);
        setMode(mode == null ? AgentMode.NORMAL : mode);
    }

    public String getPlanFilePath(Object session) {
        DeepAgentState state = loadState(session);
        String slug = state.getPlanMode().getPlanSlug();
        if (slug == null || slug.isBlank()) {
            Path current = getPlanFilePath();
            return current == null ? null : current.toString();
        }
        Path slugPath = Path.of(slug);
        if (slugPath.isAbsolute() || slug.contains("/") || slug.contains("\\") || slug.endsWith(".md")) {
            return slugPath.toString();
        }
        Path root = workspace == null ? null : workspace.root();
        if (root == null) {
            return slug;
        }
        return root.resolve(".plans").resolve(slug + ".md").normalize().toString();
    }

    public CompletableFuture<Boolean> abort(Object session) {
        requestAbort();
        invokeActive = false;
        return CompletableFuture.completedFuture(Boolean.TRUE);
    }

    /**
     * Legacy develop-compat follow-up enqueue (returns completed future).
     */
    public CompletableFuture<Map<String, Object>> followUp(String message, Object session) {
        return followUp(message, null, session);
    }

    /**
     * Legacy develop-compat follow-up enqueue (returns completed future).
     */
    public CompletableFuture<Map<String, Object>> followUp(String message, String taskId, Object session) {
        AgentSessionApi agentSession = session instanceof AgentSessionApi typed ? typed : null;
        isFollowUp(message, agentSession);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "follow_up");
        result.put("message", message);
        result.put("task_id", taskId);
        return CompletableFuture.completedFuture(result);
    }

    /**
     * Legacy develop-compat steer that returns a completed future.
     *
     * <p>Prefer {@link #steer(String, AgentSessionApi)} for new code.</p>
     */
    public CompletableFuture<Map<String, Object>> steerAsync(String message, Object session) {
        AgentSessionApi agentSession = session instanceof AgentSessionApi typed ? typed : null;
        steer(message, agentSession);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "steer");
        result.put("message", message);
        return CompletableFuture.completedFuture(result);
    }

    public Object getContextUsage(String sessionId, String contextId) {
        return Map.of("session_id", sessionId, "context_id", contextId);
    }

    public Object getCurrentContext(String sessionId, String contextId) {
        return Map.of("session_id", sessionId, "context_id", contextId);
    }

    public Object getContextOccupancy(String sessionId, String contextId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("session_id", sessionId);
        result.put("context_id", contextId);
        result.put("occupancy", 0);
        return result;
    }

    /** Accept runtime config updates without going through the legacy schema type. */
    public void configure(DeepAgentConfig runtimeConfig) {
        if (runtimeConfig == null) {
            return;
        }
        if (runtimeConfig.getSubagents() != null) {
            config.getSubagents().clear();
            config.getSubagents().addAll(runtimeConfig.getSubagents());
        }
        if (runtimeConfig.getTools() != null) {
            config.getTools().clear();
            config.getTools().addAll(runtimeConfig.getTools());
            for (Object tool : runtimeConfig.getTools()) {
                registerConfiguredTool(tool);
            }
        }
        if (runtimeConfig.getMcps() != null) {
            config.getMcps().clear();
            config.getMcps().addAll(runtimeConfig.getMcps());
        }
        if (runtimeConfig.getRails() != null) {
            config.setRails(new ArrayList<>(runtimeConfig.getRails()));
        }
        config.setTaskLoopEnabled(runtimeConfig.isEnableTaskLoop());
        config.setTaskPlanningEnabled(runtimeConfig.isEnableTaskPlanning());
        config.setEnableSkillDiscovery(runtimeConfig.isEnableSkillDiscovery());
        if (runtimeConfig.getWorkspacePath() != null && !runtimeConfig.getWorkspacePath().isBlank()) {
            config.setWorkspacePath(runtimeConfig.getWorkspacePath());
            this.workspace = new Workspace(
                    runtimeConfig.getWorkspacePath(),
                    runtimeConfig.getLanguage() == null ? "cn" : runtimeConfig.getLanguage()
            );
        }
        applyAutoRailsFromConfig();
        if (config.getRails() != null) {
            for (Object rail : config.getRails()) {
                if (rail instanceof DeepAgentRail deepAgentRail && !registeredRails.contains(deepAgentRail)) {
                    addRail(deepAgentRail);
                }
            }
        }
        if (config.isEnableTaskLoop()) {
            ensureTaskLoopRuntime();
        }
        lifecycleState = LifecycleState.INITIALIZED;
    }


    public void initTieredWorkspaceManager() {
        String basePath = config.getTenantDataRoot() != null ? config.getTenantDataRoot() : config.getWorkspacePath();
        WorkspaceStore primaryStore = new LocalWorkspaceStore(basePath);
        List<WorkspaceStore> secondaryStores = new ArrayList<>();
        if (config.getWorkspaceSecondaryTiers() != null) {
            for (String tier : config.getWorkspaceSecondaryTiers()) {
                if (WorkspaceStoreFactory.hasProvider(tier)) {
                    secondaryStores.add(WorkspaceStoreFactory.create(tier,
                            config.getWorkspaceTierConfigs().getOrDefault(tier, Map.of())));
                }
            }
        }
        this.tieredWorkspaceManager = new TieredWorkspaceManager(primaryStore, secondaryStores);
    }

    /**
     * Lifecycle states of a DeepAgent.
     * DESTROYED is terminal: initialization attempts are rejected with
     * IllegalStateException and repeated destroy calls return silently.
     *
     * @since 0.1.16
     */
    public enum LifecycleState {
        /**
         * Constructed and not yet initialized; also restored by a failed
         * initialization so the attempt is retryable.
         */
        NEW,

        /**
         * A caller is running the registration sequence; concurrent
         * first callers wait for its commit or rollback.
         */
        INITIALIZING,

        /**
         * The registration sequence committed exactly once.
         */
        INITIALIZED,

        /**
         * Destroy entered (after waiting for any in-flight
         * initialization); every registration has been released.
         */
        DESTROYED
    }

    /**
     * Per-run state of one task loop execution: the rounds collected so far and the query the next
     * round runs with.
     *
     * @since 0.1.19
     */
    private static final class TaskLoopRun {
        private final Map<String, Object> normalized;

        private final AgentSessionApi session;

        private final String sessionId;

        private final LoopCoordinator coordinator;

        private final List<Map<String, Object>> rounds = new ArrayList<>();

        private final Object baseQuery;

        private final AtomicBoolean lastRoundForwardedAnswer;

        private Object currentQuery;

        private boolean isFollowUp;

        private TaskLoopRun(Map<String, Object> normalized, AgentSessionApi session, String sessionId,
                LoopCoordinator coordinator, AtomicBoolean lastRoundForwardedAnswer) {
            this.normalized = normalized;
            this.session = session;
            this.sessionId = sessionId;
            this.coordinator = coordinator;
            this.baseQuery = normalized.getOrDefault("query", "");
            this.currentQuery = this.baseQuery;
            this.lastRoundForwardedAnswer = lastRoundForwardedAnswer;
        }
    }
}
