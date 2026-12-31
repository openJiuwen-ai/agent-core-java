/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.agents;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.schema.ContextEngineConfig;
import com.openjiuwen.core.foundation.llm.multimodal.MaterialAccessConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelHttpVersion;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.session.checkpointer.step.StepCheckpointPolicy;
import com.openjiuwen.core.singleagent.guard.ToolResultGuardConfig;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ReAct agent runtime configuration.
 *
 * <p>Mirrors Python's {@code ReActAgentConfig} in
 * {@code openjiuwen/core/single_agent/agents/react_agent.py}.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ReActAgentConfig {
    @JsonProperty("mem_scope_id")
    private String memScopeId = "";

    @JsonProperty("model_name")
    private String modelName = "";

    @JsonProperty("model_provider")
    private String modelProvider = "openai";

    @JsonProperty("api_key")
    private String apiKey = "";

    @JsonProperty("api_base")
    private String apiBase = "";

    @JsonProperty("custom_headers")
    private Map<String, Object> customHeaders;

    @JsonProperty("prompt_template_name")
    private String promptTemplateName = "";

    @JsonProperty("prompt_language")
    private String promptLanguage;

    @JsonProperty("prompt_template")
    private List<Map<String, Object>> promptTemplate = new ArrayList<>();

    @JsonProperty("max_iterations")
    private int maxIterations = 5;

    /** Stream failure retry count (excluding the first attempt). */
    @JsonProperty("stream_max_retries")
    private int streamMaxRetries = 2;

    /** Delay between stream retries in milliseconds. */
    @JsonProperty("stream_retry_delay_ms")
    private long streamRetryDelayMs = 1000;

    @JsonProperty("parallel_tool_calls")
    private boolean parallelToolCalls = true;

    @JsonProperty("max_parallel_tool_calls")
    private int maxParallelToolCalls = 3;

    /**
     * When true, a tool execution error force-finishes the task as FAILED instead of
     * continuing the ReAct loop toward a misleading COMPLETED state (issue #51).
     */
    @JsonProperty("fail_task_on_tool_error")
    private boolean shouldFailTaskOnToolError = true;

    @JsonProperty("llm_return_token_ids")
    private boolean llmReturnTokenIds;

    @JsonProperty("llm_logprobs")
    private boolean llmLogprobs;

    @JsonProperty("llm_top_logprobs")
    private int llmTopLogprobs = 1;

    /**
     * Whether the unified {@code agent_hint} KV-cache affinity protocol is
     * enabled for this agent. Mirrors Python's
     * {@code kv_cache_affinity_config.enable_kv_cache_affinity}; effective use
     * still requires the model to declare affinity capability.
     */
    @JsonProperty("enable_kv_cache_affinity")
    private boolean isEnableKvCacheAffinity;

    @JsonProperty("model_client_config")
    private ModelClientConfig modelClientConfig;

    /**
     * Per-call idle (peer silence) timeout declaration in seconds for this agent's model
     * calls; null means undeclared and the model client configuration applies.
     */
    @JsonProperty("model_stream_idle_seconds")
    private Double modelStreamIdleSeconds;

    @JsonProperty("model_config_obj")
    private ModelRequestConfig modelConfigObj;

    @JsonProperty("sys_operation_id")
    private String sysOperationId;

    @JsonProperty("context_engine_config")
    private ContextEngineConfig contextEngineConfig = defaultContextEngineConfig();

    @JsonProperty("context_processors")
    private List<ContextEngine.ProcessorSpec> contextProcessors;

    /**
     * Step-level checkpoint policy: STEP_OFF disables per-step persistence,
     * STEP_ALWAYS persists at every step boundary, STEP_AUTO decides from
     * structural and dynamic signals (default).
     */
    @JsonProperty("step_checkpoint_policy")
    private StepCheckpointPolicy stepCheckpointPolicy = StepCheckpointPolicy.STEP_AUTO;

    private Object workspace;

    @JsonProperty("material_access")
    private MaterialAccessConfig materialAccess;

    /**
     * Trust declarations for the tool-result context-poisoning guard. {@code null} keeps the
     * process-wide declarations loaded from the guard's YAML file.
     *
     * @since 0.1.19
     */
    @JsonProperty("tool_result_guard")
    private ToolResultGuardConfig toolResultGuard;

    public ReActAgentConfig configureModel(String modelName) {
        this.modelName = normalizeString(modelName);
        return this;
    }

    public ReActAgentConfig configure_model(String modelName) {
        return configureModel(modelName);
    }

    public ReActAgentConfig configureModelProvider(String provider, String apiKey, String apiBase) {
        this.modelProvider = normalizeString(provider);
        this.apiKey = normalizeString(apiKey);
        this.apiBase = normalizeString(apiBase);
        return this;
    }

    public ReActAgentConfig configure_model_provider(String provider, String apiKey, String apiBase) {
        return configureModelProvider(provider, apiKey, apiBase);
    }

    public ReActAgentConfig configurePrompt(String promptName) {
        this.promptTemplateName = normalizeString(promptName);
        return this;
    }

    public ReActAgentConfig configure_prompt(String promptName) {
        return configurePrompt(promptName);
    }

    public ReActAgentConfig configurePromptTemplate(List<? extends Map<String, ?>> promptTemplate) {
        setPromptTemplate(promptTemplate);
        return this;
    }

    public ReActAgentConfig configure_prompt_template(List<? extends Map<String, ?>> promptTemplate) {
        return configurePromptTemplate(promptTemplate);
    }

    public ReActAgentConfig configureContextEngine(Integer maxContextMessageNum,
                                                   Integer defaultWindowRoundNum,
                                                   boolean isReloadEnabled) {
        ContextEngineConfig config = new ContextEngineConfig();
        config.setMaxContextMessageNum(maxContextMessageNum);
        config.setDefaultWindowRoundNum(defaultWindowRoundNum);
        config.setEnableReload(isReloadEnabled);
        this.contextEngineConfig = config;
        return this;
    }

    public ReActAgentConfig configure_context_engine(Integer maxContextMessageNum,
                                                     Integer defaultWindowRoundNum,
                                                     boolean isReloadEnabled) {
        return configureContextEngine(maxContextMessageNum, defaultWindowRoundNum, isReloadEnabled);
    }

    public ReActAgentConfig configureMemScope(String memScopeId) {
        this.memScopeId = normalizeString(memScopeId);
        return this;
    }

    public ReActAgentConfig configure_mem_scope(String memScopeId) {
        return configureMemScope(memScopeId);
    }

    public ReActAgentConfig configureMaxIterations(int maxIterations) {
        this.maxIterations = maxIterations;
        return this;
    }

    public ReActAgentConfig configure_max_iterations(int maxIterations) {
        return configureMaxIterations(maxIterations);
    }

    /**
     * Set the stream retry parameters for streaming model calls.
     *
     * @param maxRetries max retry count (excluding the first attempt)
     * @param retryDelayMs delay between retries in milliseconds
     * @return this config
     */
    public ReActAgentConfig configureStreamRetry(int maxRetries, long retryDelayMs) {
        this.streamMaxRetries = maxRetries;
        this.streamRetryDelayMs = retryDelayMs;
        return this;
    }

    public ReActAgentConfig configureModelClient(String provider, String apiKey, String apiBase, String modelName,
                                                 boolean verifySsl) {
        return configureModelClient(provider, apiKey, apiBase, modelName, verifySsl, null);
    }

    public ReActAgentConfig configureModelClient(String provider, String apiKey, String apiBase, String modelName,
                                                 boolean verifySsl, ModelHttpVersion httpVersion) {
        this.modelProvider = normalizeString(provider);
        this.apiKey = normalizeString(apiKey);
        this.apiBase = normalizeString(apiBase);
        this.modelName = normalizeString(modelName);
        this.modelClientConfig = ModelClientConfig.builder()
                .clientProvider(provider)
                .apiKey(apiKey)
                .apiBase(apiBase)
                .verifySsl(verifySsl)
                .customHeaders(customHeaders)
                .httpVersion(httpVersion)
                .build();
        if (modelConfigObj == null) {
            modelConfigObj = ModelRequestConfig.builder().modelName(this.modelName).build();
        } else {
            modelConfigObj.setModelName(this.modelName);
        }
        return this;
    }

    public ReActAgentConfig configure_model_client(String provider, String apiKey, String apiBase, String modelName,
                                                   boolean verifySsl) {
        return configureModelClient(provider, apiKey, apiBase, modelName, verifySsl);
    }

    public ReActAgentConfig configure_model_client(String provider, String apiKey, String apiBase, String modelName,
                                                   boolean verifySsl, ModelHttpVersion httpVersion) {
        return configureModelClient(provider, apiKey, apiBase, modelName, verifySsl, httpVersion);
    }

    public ReActAgentConfig configureCustomHeaders(Map<String, Object> customHeaders) {
        setCustomHeaders(customHeaders);
        if (modelClientConfig != null) {
            modelClientConfig.setCustomHeaders(this.customHeaders);
        }
        return this;
    }

    public ReActAgentConfig configure_custom_headers(Map<String, Object> customHeaders) {
        return configureCustomHeaders(customHeaders);
    }

    public ReActAgentConfig configureContextProcessors(List<ContextEngine.ProcessorSpec> processors) {
        setContextProcessors(processors);
        return this;
    }

    public ReActAgentConfig configure_context_processors(List<ContextEngine.ProcessorSpec> processors) {
        return configureContextProcessors(processors);
    }

    /**
     * Configure multimodal material access (allowed roots, asset root and budgets).
     *
     * @param materialAccess material access configuration; {@code null} keeps framework defaults
     * @return this configuration for chaining
     * @since 0.1.17
     */
    public ReActAgentConfig configureMaterialAccess(MaterialAccessConfig materialAccess) {
        setMaterialAccess(materialAccess);
        return this;
    }

    public String getMemScopeId() {
        return memScopeId;
    }

    public void setMemScopeId(String memScopeId) {
        this.memScopeId = normalizeString(memScopeId);
    }

    public String getModelName() {
        return modelName;
    }

    public void setModelName(String modelName) {
        this.modelName = normalizeString(modelName);
    }

    public String getModelProvider() {
        return modelProvider;
    }

    public void setModelProvider(String modelProvider) {
        this.modelProvider = normalizeString(modelProvider);
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = normalizeString(apiKey);
    }

    public String getApiBase() {
        return apiBase;
    }

    public void setApiBase(String apiBase) {
        this.apiBase = normalizeString(apiBase);
    }

    public Map<String, Object> getCustomHeaders() {
        return customHeaders == null ? null : new LinkedHashMap<>(customHeaders);
    }

    public void setCustomHeaders(Map<String, Object> customHeaders) {
        this.customHeaders = customHeaders == null ? null : new LinkedHashMap<>(customHeaders);
    }

    public String getPromptTemplateName() {
        return promptTemplateName;
    }

    public void setPromptTemplateName(String promptTemplateName) {
        this.promptTemplateName = normalizeString(promptTemplateName);
    }

    public String getPromptLanguage() {
        return promptLanguage;
    }

    public void setPromptLanguage(String promptLanguage) {
        this.promptLanguage = normalizeString(promptLanguage);
    }

    public List<Map<String, Object>> getPromptTemplate() {
        return deepCopyPromptTemplate(promptTemplate);
    }

    public void setPromptTemplate(List<? extends Map<String, ?>> promptTemplate) {
        this.promptTemplate = deepCopyPromptTemplate(promptTemplate);
    }

    public int getMaxIterations() {
        return maxIterations;
    }

    public void setMaxIterations(int maxIterations) {
        this.maxIterations = maxIterations;
    }

    public int getStreamMaxRetries() {
        return streamMaxRetries;
    }

    public void setStreamMaxRetries(int streamMaxRetries) {
        this.streamMaxRetries = streamMaxRetries;
    }

    public long getStreamRetryDelayMs() {
        return streamRetryDelayMs;
    }

    public void setStreamRetryDelayMs(long streamRetryDelayMs) {
        this.streamRetryDelayMs = streamRetryDelayMs;
    }

    public boolean isParallelToolCalls() {
        return parallelToolCalls;
    }

    public void setParallelToolCalls(boolean parallelToolCalls) {
        this.parallelToolCalls = parallelToolCalls;
    }

    public int getMaxParallelToolCalls() {
        return maxParallelToolCalls;
    }

    public void setMaxParallelToolCalls(int maxParallelToolCalls) {
        this.maxParallelToolCalls = maxParallelToolCalls;
    }

    /**
     * Configure the maximum number of parallel tool calls.
     *
     * @param maxParallelToolCalls positive cap; non-positive values fall back to the default
     * @return this config for chaining
     */
    public ReActAgentConfig configureMaxParallelToolCalls(int maxParallelToolCalls) {
        this.maxParallelToolCalls = maxParallelToolCalls;
        return this;
    }

    /**
     * Python-compatible alias of {@link #configureMaxParallelToolCalls(int)}.
     *
     * @param maxParallelToolCalls positive cap; non-positive values fall back to the default
     * @return this config for chaining
     */
    public ReActAgentConfig configure_max_parallel_tool_calls(int maxParallelToolCalls) {
        return configureMaxParallelToolCalls(maxParallelToolCalls);
    }

    public boolean isShouldFailTaskOnToolError() {
        return shouldFailTaskOnToolError;
    }

    public void setShouldFailTaskOnToolError(boolean shouldFailTaskOnToolError) {
        this.shouldFailTaskOnToolError = shouldFailTaskOnToolError;
    }

    public ReActAgentConfig configureFailTaskOnToolError(boolean shouldFailTaskOnToolError) {
        this.shouldFailTaskOnToolError = shouldFailTaskOnToolError;
        return this;
    }

    public boolean isLlmReturnTokenIds() {
        return llmReturnTokenIds;
    }

    /**
     * Returns the per-call idle timeout declaration, or null when undeclared.
     *
     * @return idle timeout in seconds, nullable
     */
    public Double getModelStreamIdleSeconds() {
        return modelStreamIdleSeconds;
    }

    /**
     * Sets the per-call idle (peer silence) timeout declaration; null means undeclared.
     *
     * @param modelStreamIdleSeconds idle timeout in seconds, nullable
     */
    public void setModelStreamIdleSeconds(Double modelStreamIdleSeconds) {
        this.modelStreamIdleSeconds = modelStreamIdleSeconds;
    }

    /**
     * Chain-style setter for the per-call idle timeout declaration.
     *
     * @param modelStreamIdleSeconds idle timeout in seconds, nullable
     * @return this config
     */
    public ReActAgentConfig configureModelStreamIdleSeconds(Double modelStreamIdleSeconds) {
        this.modelStreamIdleSeconds = modelStreamIdleSeconds;
        return this;
    }

    public void setLlmReturnTokenIds(boolean llmReturnTokenIds) {
        this.llmReturnTokenIds = llmReturnTokenIds;
    }

    public boolean isLlmLogprobs() {
        return llmLogprobs;
    }

    public void setLlmLogprobs(boolean llmLogprobs) {
        this.llmLogprobs = llmLogprobs;
    }

    /**
     * Whether the agent-level affinity switch is on.
     *
     * @return true when affinity is requested
     * @since 0.1.16
     */
    public boolean isEnableKvCacheAffinity() {
        return isEnableKvCacheAffinity;
    }

    /**
     * Set the agent-level affinity switch.
     *
     * @param isEnableKvCacheAffinity affinity switch
     * @since 0.1.16
     */
    public void setEnableKvCacheAffinity(boolean isEnableKvCacheAffinity) {
        this.isEnableKvCacheAffinity = isEnableKvCacheAffinity;
    }

    public int getLlmTopLogprobs() {
        return llmTopLogprobs;
    }

    public void setLlmTopLogprobs(int llmTopLogprobs) {
        this.llmTopLogprobs = llmTopLogprobs;
    }

    public ModelClientConfig getModelClientConfig() {
        return modelClientConfig;
    }

    public void setModelClientConfig(ModelClientConfig modelClientConfig) {
        this.modelClientConfig = modelClientConfig;
    }

    public ModelRequestConfig getModelConfigObj() {
        return modelConfigObj;
    }

    public void setModelConfigObj(ModelRequestConfig modelConfigObj) {
        this.modelConfigObj = modelConfigObj;
    }

    public String getSysOperationId() {
        return sysOperationId;
    }

    public void setSysOperationId(String sysOperationId) {
        this.sysOperationId = sysOperationId;
    }

    public ContextEngineConfig getContextEngineConfig() {
        return contextEngineConfig;
    }

    public void setContextEngineConfig(ContextEngineConfig contextEngineConfig) {
        this.contextEngineConfig = contextEngineConfig == null ? defaultContextEngineConfig() : contextEngineConfig;
    }

    public List<ContextEngine.ProcessorSpec> getContextProcessors() {
        return contextProcessors == null ? null : new ArrayList<>(contextProcessors);
    }

    public void setContextProcessors(List<ContextEngine.ProcessorSpec> contextProcessors) {
        this.contextProcessors = contextProcessors == null ? null : new ArrayList<>(contextProcessors);
    }

    public Object getWorkspace() {
        return workspace;
    }

    public void setWorkspace(Object workspace) {
        this.workspace = workspace;
    }

    /**
     * Get the agent-level step checkpoint policy default.
     *
     * @return configured policy, never null after construction
     */
    public StepCheckpointPolicy getStepCheckpointPolicy() {
        return stepCheckpointPolicy;
    }

    /**
     * Set the agent-level step checkpoint policy default.
     *
     * @param stepCheckpointPolicy policy value; null falls back to {@code STEP_AUTO}
     */
    public void setStepCheckpointPolicy(StepCheckpointPolicy stepCheckpointPolicy) {
        this.stepCheckpointPolicy = stepCheckpointPolicy == null
                ? StepCheckpointPolicy.STEP_AUTO
                : stepCheckpointPolicy;
    }
    
    /**
     * Return the multimodal material access configuration.
     *
     * @return configured material access; {@code null} keeps framework defaults
     * @since 0.1.17
     */
    public MaterialAccessConfig getMaterialAccess() {
        return materialAccess;
    }

    /**
     * Set the multimodal material access configuration.
     *
     * @param materialAccess material access configuration; {@code null} keeps framework defaults
     * @since 0.1.17
     */
    public void setMaterialAccess(MaterialAccessConfig materialAccess) {
        this.materialAccess = materialAccess;
    }

    /**
     * Return the tool-result guard trust declarations.
     *
     * @return configured declarations, or {@code null} when the default file applies
     * @since 0.1.19
     */
    public ToolResultGuardConfig getToolResultGuard() {
        return toolResultGuard;
    }

    /**
     * Set the tool-result guard trust declarations.
     *
     * @param toolResultGuard trust declarations; {@code null} keeps the default file
     * @since 0.1.19
     */
    public void setToolResultGuard(ToolResultGuardConfig toolResultGuard) {
        this.toolResultGuard = toolResultGuard;
    }

    /**
     * Chain-style setter for the tool-result guard trust declarations.
     *
     * @param toolResultGuard trust declarations; may be {@code null}
     * @return this configuration for chaining
     * @since 0.1.19
     */
    public ReActAgentConfig configureToolResultGuard(ToolResultGuardConfig toolResultGuard) {
        setToolResultGuard(toolResultGuard);
        return this;
    }

    private static ContextEngineConfig defaultContextEngineConfig() {
        ContextEngineConfig config = new ContextEngineConfig();
        config.setMaxContextMessageNum(200);
        config.setDefaultWindowRoundNum(10);
        return config;
    }

    private static String normalizeString(String value) {
        return value == null ? "" : value;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        protected final ReActAgentConfig config;

        protected Builder() {
            this(new ReActAgentConfig());
        }

        protected Builder(ReActAgentConfig config) {
            if (config == null) {
                throw new IllegalArgumentException("config must not be null");
            }
            this.config = config;
        }

        public Builder memScopeId(String memScopeId) {
            config.setMemScopeId(memScopeId);
            return this;
        }

        public Builder modelName(String modelName) {
            config.setModelName(modelName);
            return this;
        }

        public Builder modelProvider(String modelProvider) {
            config.setModelProvider(modelProvider);
            return this;
        }

        public Builder apiKey(String apiKey) {
            config.setApiKey(apiKey);
            return this;
        }

        public Builder apiBase(String apiBase) {
            config.setApiBase(apiBase);
            return this;
        }

        public Builder customHeaders(Map<String, Object> customHeaders) {
            config.setCustomHeaders(customHeaders);
            return this;
        }

        public Builder promptTemplateName(String promptTemplateName) {
            config.setPromptTemplateName(promptTemplateName);
            return this;
        }

        public Builder promptLanguage(String promptLanguage) {
            config.setPromptLanguage(promptLanguage);
            return this;
        }

        public Builder promptTemplate(List<? extends Map<String, ?>> promptTemplate) {
            config.setPromptTemplate(promptTemplate);
            return this;
        }

        public Builder maxIterations(int maxIterations) {
            config.setMaxIterations(maxIterations);
            return this;
        }

        public Builder streamMaxRetries(int streamMaxRetries) {
            config.setStreamMaxRetries(streamMaxRetries);
            return this;
        }

        public Builder streamRetryDelayMs(long streamRetryDelayMs) {
            config.setStreamRetryDelayMs(streamRetryDelayMs);
            return this;
        }

        public Builder parallelToolCalls(boolean parallelToolCalls) {
            config.setParallelToolCalls(parallelToolCalls);
            return this;
        }

        /**
         * Configure the maximum number of parallel tool calls on the builder.
         *
         * @param maxParallelToolCalls positive cap; non-positive values fall back to the default
         * @return this builder
         */
        public Builder maxParallelToolCalls(int maxParallelToolCalls) {
            config.setMaxParallelToolCalls(maxParallelToolCalls);
            return this;
        }

        /**
         * Configure whether tool execution errors should force-finish the task.
         *
         * @param shouldFailTaskOnToolError true to fail the task on tool error
         * @return this builder
         * @since 0.1.16
         */
        public Builder shouldFailTaskOnToolError(boolean shouldFailTaskOnToolError) {
            config.setShouldFailTaskOnToolError(shouldFailTaskOnToolError);
            return this;
        }

        public Builder llmReturnTokenIds(boolean llmReturnTokenIds) {
            config.setLlmReturnTokenIds(llmReturnTokenIds);
            return this;
        }

        public Builder llmLogprobs(boolean llmLogprobs) {
            config.setLlmLogprobs(llmLogprobs);
            return this;
        }

        public Builder llmTopLogprobs(int llmTopLogprobs) {
            config.setLlmTopLogprobs(llmTopLogprobs);
            return this;
        }

        public Builder modelClientConfig(ModelClientConfig modelClientConfig) {
            config.setModelClientConfig(modelClientConfig);
            return this;
        }

        public Builder modelConfigObj(ModelRequestConfig modelConfigObj) {
            config.setModelConfigObj(modelConfigObj);
            return this;
        }

        public Builder sysOperationId(String sysOperationId) {
            config.setSysOperationId(sysOperationId);
            return this;
        }

        public Builder contextEngineConfig(ContextEngineConfig contextEngineConfig) {
            config.setContextEngineConfig(contextEngineConfig);
            return this;
        }

        public Builder contextProcessors(List<ContextEngine.ProcessorSpec> contextProcessors) {
            config.setContextProcessors(contextProcessors);
            return this;
        }

        public Builder workspace(Object workspace) {
            config.setWorkspace(workspace);
            return this;
        }

        /**
         * Configure the agent-level step checkpoint policy.
         *
         * @param stepCheckpointPolicy policy value
         * @return this builder
         */
        public Builder stepCheckpointPolicy(StepCheckpointPolicy stepCheckpointPolicy) {
            config.setStepCheckpointPolicy(stepCheckpointPolicy);
            return this;
        }
        
        /**
         * Configure multimodal material access on the builder.
         *
         * @param materialAccess material access configuration; may be {@code null}
         * @return this builder
         * @since 0.1.17
         */
        public Builder materialAccess(MaterialAccessConfig materialAccess) {
            config.setMaterialAccess(materialAccess);
            return this;
        }

        /**
         * Configure the tool-result guard trust declarations.
         *
         * @param toolResultGuard trust declarations; may be {@code null}
         * @return this builder
         * @since 0.1.19
         */
        public Builder toolResultGuard(ToolResultGuardConfig toolResultGuard) {
            config.setToolResultGuard(toolResultGuard);
            return this;
        }

        public ReActAgentConfig build() {
            return config;
        }
    }

    private static List<Map<String, Object>> deepCopyPromptTemplate(List<? extends Map<String, ?>> source) {
        List<Map<String, Object>> copy = new ArrayList<>();
        if (source != null) {
            for (Map<String, ?> message : source) {
                copy.add(message == null ? new LinkedHashMap<>() : new LinkedHashMap<>(message));
            }
        }
        return copy;
    }
}
