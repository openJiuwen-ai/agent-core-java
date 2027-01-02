/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.context_evolver.service;

import com.openjiuwen.extensions.context_evolver.core.config.Config;
import com.openjiuwen.extensions.context_evolver.core.context.RuntimeContext;
import com.openjiuwen.extensions.context_evolver.core.context.ServiceContext;
import com.openjiuwen.extensions.context_evolver.core.op.BaseOp;
import com.openjiuwen.extensions.context_evolver.core.op.SequentialOp;
import com.openjiuwen.extensions.context_evolver.core.MemoryPersistenceHelper;
import com.openjiuwen.extensions.context_evolver.core.schema.VectorNode;
import com.openjiuwen.extensions.context_evolver.core.vector_store.MemoryVectorStore;
import com.openjiuwen.core.foundation.store.Embedding;
import com.openjiuwen.core.foundation.store.EmbeddingConfig;
import com.openjiuwen.core.retrieval.embedding.APIEmbedding;
import com.openjiuwen.extensions.context_evolver.retrieve.task.reme.ReMeAsyncLlm;
import com.openjiuwen.extensions.context_evolver.retrieve.task.reasoning_bank.MattsAsyncLlm;
import com.openjiuwen.extensions.context_evolver.summary.task.ace.AceAsyncLlm;
import com.openjiuwen.extensions.context_evolver.summary.task.reme.ReMeSummaryAsyncLlm;
import com.openjiuwen.extensions.context_evolver.summary.task.reasoning_bank.ReasoningBankAsyncLlm;
import com.openjiuwen.extensions.context_evolver.retrieve.task.ace.RecallMemoryOp;
import com.openjiuwen.extensions.context_evolver.retrieve.task.reme.RerankMemoryOp;
import com.openjiuwen.extensions.context_evolver.retrieve.task.reme.RewriteMemoryOp;
import com.openjiuwen.extensions.context_evolver.schema.ACEMemory;
import com.openjiuwen.extensions.context_evolver.schema.ACERetrievedMemory;
import com.openjiuwen.extensions.context_evolver.schema.ReMeMemory;
import com.openjiuwen.extensions.context_evolver.schema.ReMeMemoryMetadata;
import com.openjiuwen.extensions.context_evolver.schema.ReMeRetrievedMemory;
import com.openjiuwen.extensions.context_evolver.schema.ReasoningBankMemory;
import com.openjiuwen.extensions.context_evolver.schema.ReasoningBankMemoryItem;
import com.openjiuwen.extensions.context_evolver.schema.ReasoningBankRetrievedMemory;
import com.openjiuwen.extensions.context_evolver.schema.RetrieveResponse;
import com.openjiuwen.extensions.context_evolver.schema.SchemaUtils;
import com.openjiuwen.extensions.context_evolver.schema.SummarizeResponse;
import com.openjiuwen.extensions.context_evolver.schema.memory.PersonalMemory;
import com.openjiuwen.extensions.context_evolver.schema.memory.TaskMemory;
import com.openjiuwen.extensions.context_evolver.summary.task.ace.ApplyDeltaOp;
import com.openjiuwen.extensions.context_evolver.summary.task.ace.CurateOp;
import com.openjiuwen.extensions.context_evolver.summary.task.ace.LoadPlaybookOp;
import com.openjiuwen.extensions.context_evolver.summary.task.ace.ReflectOp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Mirrors Python's {@code TaskMemoryService} in
 * {@code openjiuwen/extensions/context_evolver/service/task_memory_service.py}.
 * <p>
 * Service for task memory retrieval and summarization.
 */
public class TaskMemoryService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TaskMemoryService.class);

    private final ReentrantLock stateLock = new ReentrantLock();
    private final ServiceContext serviceContext;
    private final MemoryVectorStore vectorStore;
    private String retrievalAlgorithm;
    private String summaryAlgorithm;
    private final String persistType;
    private final String persistPath;
    private final String milvusHost;
    private final int milvusPort;
    private final String milvusCollection;
    private final String apiBase;
    private final String configPath;
    private final MemoryPersistenceHelper persistenceHelper;
    private BaseOp retrieveFlow;
    private BaseOp summaryFlow;

    public TaskMemoryService() {
        this(null, null, null, null, null, null);
    }

    public TaskMemoryService(
            String llmModel,
            String embeddingModel,
            String apiKey,
            String retrievalAlgo,
            String summaryAlgo
    ) {
        this(llmModel, embeddingModel, apiKey, retrievalAlgo, summaryAlgo, null);
    }

    public TaskMemoryService(
            String llmModel,
            String embeddingModel,
            String apiKey,
            String retrievalAlgo,
            String summaryAlgo,
            String configPath
    ) {
        this(llmModel, embeddingModel, apiKey, retrievalAlgo, summaryAlgo, configPath, null, null);
    }

    public TaskMemoryService(
            String llmModel,
            String embeddingModel,
            String apiKey,
            String retrievalAlgo,
            String summaryAlgo,
            String configPath,
            String persistType,
            String persistPath
    ) {
        this(llmModel, embeddingModel, apiKey, retrievalAlgo, summaryAlgo, configPath,
                persistType, persistPath, null, 19530, null);
    }

    public TaskMemoryService(
            String llmModel,
            String embeddingModel,
            String apiKey,
            String retrievalAlgo,
            String summaryAlgo,
            String configPath,
            String persistType,
            String persistPath,
            String milvusHost,
            int milvusPort,
            String milvusCollection
    ) {
        this(llmModel, embeddingModel, apiKey, retrievalAlgo, summaryAlgo, configPath,
                persistType, persistPath, milvusHost, milvusPort, milvusCollection, null);
    }

    public TaskMemoryService(
            String llmModel,
            String embeddingModel,
            String apiKey,
            String retrievalAlgo,
            String summaryAlgo,
            String configPath,
            String persistType,
            String persistPath,
            String milvusHost,
            int milvusPort,
            String milvusCollection,
            String apiBase
    ) {
        this.serviceContext = ServiceContext.isolated();
        this.vectorStore = new MemoryVectorStore();
        this.configPath = configPath;

        String configuredApiBase = apiBase != null ? apiBase : configString(configPath, "API_BASE", null);
        this.apiBase = configuredApiBase == null || configuredApiBase.isBlank()
                ? "https://api.openai.com/v1"
                : configuredApiBase.strip();
        this.retrievalAlgorithm = normalizeAlgoName(
                retrievalAlgo != null ? retrievalAlgo : configString(configPath, "RETRIEVAL_ALGO", "ACE")
        );
        this.summaryAlgorithm = normalizeAlgoName(
                summaryAlgo != null ? summaryAlgo : configString(configPath, "SUMMARY_ALGO", "ACE")
        );
        this.persistType = normalizePersistType(
                persistType != null ? persistType : configString(configPath, "PERSIST_TYPE", "json")
        );
        this.persistPath = persistPath != null && !persistPath.isBlank()
                ? persistPath
                : configString(configPath, "PERSIST_PATH", "./memories/{algo_name}/{user_id}.json");
        this.milvusHost = milvusHost != null && !milvusHost.isBlank()
                ? milvusHost
                : configString(configPath, "MILVUS_HOST", "localhost");
        this.milvusPort = milvusPort > 0 ? milvusPort : configInt(configPath, "MILVUS_PORT", 19530);
        this.milvusCollection = milvusCollection != null && !milvusCollection.isBlank()
                ? milvusCollection
                : configString(configPath, "MILVUS_COLLECTION", "vector_nodes");
        this.persistenceHelper = this.persistType != null
                ? new MemoryPersistenceHelper(
                this.persistType,
                this.persistPath,
                this.milvusHost,
                this.milvusPort,
                this.milvusCollection
        )
                : null;

        this.retrieveFlow = createRetrieveFlow(configPath);
        this.summaryFlow = createSummaryFlow(configPath);
        retrieveFlow.bindServiceContext(serviceContext);
        summaryFlow.bindServiceContext(serviceContext);
        String llm = llmModel != null
                ? llmModel
                : configString(configPath, "MODEL_NAME", configString(configPath, "LLM_MODEL", "gpt-5.2"));
        String resolvedApiKey = apiKey != null ? apiKey : configString(configPath, "API_KEY", null);
        String embedding = embeddingModel != null
                ? embeddingModel
                : configString(configPath, "EMBEDDING_MODEL", "text-embedding-3-small");
        Object llmService = createLlm(llm, resolvedApiKey);
        Object embeddingService = createEmbeddingModel(embedding, resolvedApiKey);
        registerServices(retrieveFlow, llmService, embeddingService, resolvedApiKey);
        registerServices(summaryFlow, llmService, embeddingService, resolvedApiKey);

        log.info(
                "TaskMemoryService initialized with retrieval={}, summary={}, persistence={}",
                retrievalAlgorithm,
                summaryAlgorithm,
                this.persistType != null ? this.persistType : "disabled"
        );
    }

    public static String normalizeAlgoName(String algo) {
        if (algo == null) {
            return "ACE";
        }
        String upper = algo.toUpperCase();
        if ("RB".equals(upper) || "REASONINGBANK".equals(upper)) {
            return "ReasoningBank";
        }
        if ("REME".equals(upper)) {
            return "ReMe";
        }
        if ("REFCON".equals(upper)) {
            return "RefCon";
        }
        if ("DIVCON".equals(upper)) {
            return "DivCon";
        }
        if ("ACE".equals(upper)) {
            return "ACE";
        }
        throw new IllegalArgumentException(
                "Invalid algorithm '" + algo + "'. Must be one of: ACE, ReasoningBank, ReMe, RefCon, DivCon."
        );
    }

    private String normalizePersistType(String type) {
        if (type == null || type.isBlank()) {
            return null;
        }
        return type.toLowerCase(Locale.ROOT);
    }

    private BaseOp createRetrieveFlow() {
        return createRetrieveFlow(null);
    }

    private BaseOp createRetrieveFlow(String configPath) {
        return switch (retrievalAlgorithm) {
            case "ReasoningBank" ->
                    new com.openjiuwen.extensions.context_evolver.retrieve.task.reasoning_bank.RecallMemoryOp(
                            configInt(configPath, "TOPK_QUERY", 1)
                    );
            case "ReMe" -> createReMeRetrieveFlow(
                    configInt(configPath, "TOPK_RETRIEVAL", 10),
                    configBoolean(configPath, "LLM_RERANK", true),
                    configInt(configPath, "TOPK_RERANK", 5),
                    configBoolean(configPath, "LLM_REWRITE", true)
            );
            case "RefCon", "DivCon" -> createReMeRetrieveFlow(10, true, 5, true);
            default -> new RecallMemoryOp();
        };
    }

    private SequentialOp createReMeRetrieveFlow(
            int topkRetrieval,
            boolean llmRerank,
            int topkRerank,
            boolean llmRewrite) {
        return new SequentialOp(
                new com.openjiuwen.extensions.context_evolver.retrieve.task.reme.RecallMemoryOp(topkRetrieval),
                new RerankMemoryOp(llmRerank, topkRerank),
                new RewriteMemoryOp(llmRewrite)
        );
    }

    private BaseOp createSummaryFlow() {
        return createSummaryFlow(null);
    }

    private BaseOp createSummaryFlow(String configPath) {
        return switch (summaryAlgorithm) {
            case "ACE" -> createAceSummaryFlow(configPath);
            case "ReasoningBank" -> createReasoningBankSummaryFlow();
            case "ReMe", "RefCon", "DivCon" -> createReMeSummaryFlow(configPath);
            default -> throw new IllegalArgumentException(
                    "Invalid summary algorithm '" + summaryAlgorithm
                            + "'. Must be one of: ACE, ReasoningBank, ReMe, RefCon, DivCon."
            );
        };
    }

    private BaseOp createAceSummaryFlow(String configPath) {
        boolean isUseGroundTruth = configBoolean(configPath, "USE_GROUNDTRUTH", false);
        int maxPlaybookSize = configInt(configPath, "MAX_PLAYBOOK_SIZE", 50);
        SequentialOp flow = new SequentialOp(
                new LoadPlaybookOp(),
                new ReflectOp(isUseGroundTruth),
                new CurateOp(),
                new ApplyDeltaOp(maxPlaybookSize)
        );
        return appendPersist(flow, "ACE");
    }

    private BaseOp createReasoningBankSummaryFlow() {
        SequentialOp flow = new SequentialOp(
                new ReasoningBankSummarizeMemoryOp(),
                new com.openjiuwen.extensions.context_evolver.summary.task.reasoning_bank.UpdateVectorStoreOp()
        );
        return appendPersist(flow, "ReasoningBank");
    }

    private BaseOp createReMeSummaryFlow(String configPath) {
        SequentialOp flow = new SequentialOp(
                new ReMeSummarizeMemoryOp(
                        configBoolean(configPath, "EXTRACT_BEST_TRAJ", true),
                        configBoolean(configPath, "EXTRACT_WORST_TRAJ", true),
                        configBoolean(configPath, "EXTRACT_COMPARATIVE_TRAJ", true),
                        configBoolean(configPath, "MEMORY_VALIDATION", true),
                        configBoolean(configPath, "MEMORY_DEDUPLICATION", true)
                ),
                new com.openjiuwen.extensions.context_evolver.summary.task.reme.UpdateVectorStoreOp()
        );
        return appendPersist(flow, "ReMe");
    }

    private BaseOp appendPersist(BaseOp flow, String algorithm) {
        BaseOp persistOp = createPersistOp(algorithm);
        if (persistOp == null) {
            return flow;
        }
        return flow.then(persistOp);
    }

    private BaseOp createPersistOp(String algorithm) {
        if (persistType == null) {
            return null;
        }
        return switch (algorithm) {
            case "ReasoningBank" ->
                    new com.openjiuwen.extensions.context_evolver.summary.task.reasoning_bank.PersistMemoryOp(
                            persistType, persistPath, milvusHost, milvusPort, milvusCollection);
            case "ReMe" -> new com.openjiuwen.extensions.context_evolver.summary.task.reme.PersistMemoryOp(
                    persistType, persistPath, milvusHost, milvusPort, milvusCollection);
            default -> new com.openjiuwen.extensions.context_evolver.summary.task.ace.PersistMemoryOp(
                    persistType, persistPath, milvusHost, milvusPort, milvusCollection);
        };
    }

    public String getRetrievalAlgorithm() {
        return retrievalAlgorithm;
    }

    public String getSummaryAlgorithm() {
        return summaryAlgorithm;
    }

    public String getPersistType() {
        return persistType;
    }

    public String getPersistPath() {
        return persistPath;
    }

    public String getMilvusHost() {
        return milvusHost;
    }

    public int getMilvusPort() {
        return milvusPort;
    }

    public String getMilvusCollection() {
        return milvusCollection;
    }

    private void registerServices(BaseOp flow, Object llmService, Object embeddingService, String apiKey) {
        if (flow == null) {
            return;
        }
        ServiceContext context = flow.getServiceContext();
        context.registerService("llm", llmService);
        context.registerService("embedding_model", embeddingService);
        context.registerService("vector_store", vectorStore);
        if (apiKey != null) {
            context.registerService("api_key", apiKey);
        }
        for (BaseOp child : flow.children()) {
            registerServices(child, llmService, embeddingService, apiKey);
        }
    }

    public String getApiBase() {
        return apiBase;
    }

    public void reconfigure(String algorithm) {
        stateLock.lock();
        try {
            String normalized = normalizeAlgoName(algorithm);
            retrievalAlgorithm = normalized;
            summaryAlgorithm = normalized;
            retrieveFlow = createRetrieveFlow(configPath);
            summaryFlow = createSummaryFlow(configPath);
            retrieveFlow.bindServiceContext(serviceContext);
            summaryFlow.bindServiceContext(serviceContext);
            registerServices(retrieveFlow, serviceContext.getLlm(),
                    serviceContext.getEmbeddingModel(), serviceContext.getService("api_key") == null
                            ? null : String.valueOf(serviceContext.getService("api_key")));
            registerServices(summaryFlow, serviceContext.getLlm(),
                    serviceContext.getEmbeddingModel(), serviceContext.getService("api_key") == null
                            ? null : String.valueOf(serviceContext.getService("api_key")));
            log.info(
                    "TaskMemoryService reconfigured: retrieval={}, summary={}",
                    retrievalAlgorithm,
                    summaryAlgorithm
            );
        } finally {
            stateLock.unlock();
        }
    }

    public MemoryPersistenceHelper getPersistenceHelper() {
        return persistenceHelper;
    }

    public MemoryVectorStore getVectorStore() {
        return vectorStore;
    }

    @Override
    public void close() {
        Object embedding = serviceContext.getEmbeddingModel();
        if (embedding instanceof com.openjiuwen.core.foundation.store.Embedding closeableEmbedding) {
            closeableEmbedding.close();
        }
    }

    public BaseOp getRetrieveFlow() {
        return retrieveFlow;
    }

    public BaseOp getSummaryFlow() {
        return summaryFlow;
    }

    public void loadMemories(String userId) {
        if (persistenceHelper == null || userId == null || userId.isBlank()) {
            return;
        }

        String algoName = persistenceAlgoName(summaryAlgorithm);
        try {
            Map<String, Object> data = persistenceHelper.load(userId, algoName);
            if (data == null || data.isEmpty()) {
                return;
            }
            for (Map.Entry<String, Object> entry : data.entrySet()) {
                if (!(entry.getValue() instanceof Map<?, ?> nodeData)) {
                    continue;
                }
                VectorNode node = VectorNode.fromDict(SchemaUtils.mapValue(nodeData));
                if (node.getEmbedding() == null) {
                    node.setEmbedding(defaultEmbeddingFor(node.getContent()));
                }
                vectorStore.loadNode(entry.getKey(), node);
            }
            log.info("Loaded {} persisted {} memories for user={}", data.size(), algoName, userId);
        } catch (Exception error) {
            log.warn("Failed to load persisted memories for user={}: {}", userId, error.getMessage());
        }
    }

    public CompletableFuture<RetrieveResponse> retrieveResponse(String userId, String query) {
        log.info(
                "Retrieving task memory for user={}, query='{}'",
                userId,
                query != null && query.length() > 50 ? query.substring(0, 50) + "..." : query
        );

        RuntimeContext context = new RuntimeContext();
        context.set("user_id", userId);
        context.set("query", query);

        return retrieveFlow.execute(context).thenApply(ignored -> {
            List<Object> normalized = normalizeRetrievedMemories(contextList(context, "retrieved_memories"));
            String memoryString = switch (retrievalAlgorithm) {
                case "ReMe", "RefCon", "DivCon", "Our" -> {
                    String rewritten = contextString(context, "memory_string", "");
                    yield rewritten != null && !rewritten.isBlank() ? rewritten : formatMemoryString(normalized);
                }
                default -> formatMemoryString(normalized);
            };
            return new RetrieveResponse("success", memoryString, normalized);
        });
    }

    public CompletableFuture<Map<String, Object>> retrieve(String userId, String query) {
        return retrieveResponse(userId, query).thenApply(RetrieveResponse::toMap);
    }

    public CompletableFuture<SummarizeResponse> summarizeResponse(
            String userId,
            String matts,
            String query,
            List<?> trajectories
    ) {
        return summarizeResponse(userId, matts, query, trajectories, null, null);
    }

    public CompletableFuture<Map<String, Object>> summarize(
            String userId,
            String matts,
            String query,
            List<?> trajectories
    ) {
        return summarizeResponse(userId, matts, query, trajectories).thenApply(SummarizeResponse::toMap);
    }

    public CompletableFuture<SummarizeResponse> summarizeResponse(
            String userId,
            String matts,
            String query,
            List<?> trajectories,
            List<Boolean> labels,
            List<? extends Number> scores
    ) {
        log.info("Summarizing {} trajectories for user={}", trajectories != null ? trajectories.size() : 0, userId);

        RuntimeContext context = new RuntimeContext();
        context.set("user_id", userId);
        context.set("matts", matts != null ? matts : "none");
        context.set("query", query);
        context.set("trajectories", trajectories != null ? trajectories : List.of());
        if (labels != null) {
            context.set("label", labels);
        }
        if (scores != null) {
            context.set("score", normalizeScores(scores));
        }

        return summaryFlow.execute(context).thenApply(ignored -> {
            List<Object> normalized = normalizeSummarizedMemories(contextList(context, "memories"), userId);
            return new SummarizeResponse("success", normalized);
        });
    }

    public CompletableFuture<Map<String, Object>> summarize(
            String userId,
            String matts,
            String query,
            List<?> trajectories,
            List<Boolean> labels,
            List<? extends Number> scores
    ) {
        return summarizeResponse(userId, matts, query, trajectories, labels, scores)
                .thenApply(SummarizeResponse::toMap);
    }

    public CompletableFuture<Map<String, Object>> addMemory(String userId, AddMemoryRequest request) {
        try {
            VectorNode node = createManualMemoryNode(userId, request);
            node.setEmbedding(defaultEmbeddingFor(node.getContent()));

            return vectorStore.asyncUpsert(node).thenApply(ignored -> {
                persistNodes(userId, List.of(node));
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("status", "success");
                result.put("memory_id", node.getId());
                result.put("user_id", userId);
                result.put("algorithm", summaryAlgorithm);
                return result;
            });
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    public CompletableFuture<Map<String, Object>> getPlaybook(String userId) {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("workspace_id", userId);

        List<Map<String, Object>> memories = new ArrayList<>();
        for (VectorNode node : vectorStore.getAll(filter)) {
            memories.add(payloadMap(decodeStoredMemory(node)));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("user_id", userId);
        result.put("memory_count", memories.size());
        result.put("memories", memories);
        return CompletableFuture.completedFuture(result);
    }

    public CompletableFuture<Map<String, Object>> clearPlaybook(String userId) {
        log.warn("Clearing playbook for user={}", userId);

        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("workspace_id", userId);
        List<VectorNode> existing = vectorStore.getAll(filter);

        List<CompletableFuture<Boolean>> deletions = new ArrayList<>();
        for (VectorNode node : existing) {
            deletions.add(vectorStore.asyncDelete(node.getId()));
        }

        return CompletableFuture.allOf(deletions.toArray(CompletableFuture[]::new)).thenApply(ignored -> {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", "success");
            result.put("message", "Cleared playbook for user " + userId);
            return result;
        });
    }

    private VectorNode createManualMemoryNode(String userId, AddMemoryRequest request) {
        if (request == null || request.getContent() == null || request.getContent().isBlank()) {
            throw new IllegalArgumentException("Memory content is required");
        }

        return switch (summaryAlgorithm) {
            case "ReasoningBank" -> createReasoningBankMemory(userId, request).toVectorNode();
            case "ReMe", "RefCon", "DivCon", "Our" -> createReMeMemory(userId, request).toVectorNode();
            default -> createAceMemory(userId, request).toVectorNode();
        };
    }

    private ACEMemory createAceMemory(String userId, AddMemoryRequest request) {
        String section = request.getSection();
        if (section == null || section.isBlank()) {
            throw new IllegalArgumentException("ACE algorithm requires 'content' and 'section' parameters");
        }

        Instant now = Instant.now();
        ACEMemory memory = new ACEMemory(
                ACEMemory.generateId(section, request.getContent()),
                section,
                request.getContent()
        );
        memory.setWorkspaceId(userId);
        memory.setHelpful(0);
        memory.setHarmful(0);
        memory.setNeutral(0);
        memory.setCreatedAt(now);
        memory.setUpdatedAt(now);
        return memory;
    }

    private ReasoningBankMemory createReasoningBankMemory(String userId, AddMemoryRequest request) {
        if (request.getTitle() == null || request.getDescription() == null) {
            throw new IllegalArgumentException(
                    "ReasoningBank requires 'title', 'description' and 'content' parameters"
            );
        }

        ReasoningBankMemory memory = new ReasoningBankMemory();
        memory.setWorkspaceId(userId);
        memory.setQuery(request.getQuery() != null ? request.getQuery() : request.getDescription());
        memory.setLabel(request.getLabel());
        memory.setMemory(List.of(
                new ReasoningBankMemoryItem(request.getTitle(), request.getDescription(), request.getContent())
        ));
        return memory;
    }

    private ReMeMemory createReMeMemory(String userId, AddMemoryRequest request) {
        if (request.getWhenToUse() == null || request.getWhenToUse().isBlank()) {
            throw new IllegalArgumentException("ReMe algorithm requires 'when_to_use' parameter");
        }

        Instant now = Instant.now();
        ReMeMemoryMetadata metadata = new ReMeMemoryMetadata();
        metadata.setTags(List.of());
        metadata.setStepType("manual");
        metadata.setToolsUsed(List.of());
        metadata.setConfidence(1.0d);
        metadata.setFreq(1);
        metadata.setUtility(1.0d);

        ReMeMemory memory = new ReMeMemory();
        memory.setWorkspaceId(userId);
        memory.setWhenToUse(request.getWhenToUse());
        memory.setContent(request.getContent());
        memory.setScore(1.0d);
        memory.setCreatedAt(now);
        memory.setUpdatedAt(now);
        memory.setMetadata(metadata);
        return memory;
    }

    private List<Double> normalizeScores(List<? extends Number> scores) {
        List<Double> normalized = new ArrayList<>();
        if (scores == null) {
            return normalized;
        }
        for (Number score : scores) {
            if (score != null) {
                normalized.add(score.doubleValue());
            }
        }
        return normalized;
    }

    private List<Object> normalizeRetrievedMemories(List<?> rawMemories) {
        List<Object> normalized = new ArrayList<>();
        if (rawMemories == null) {
            return normalized;
        }

        for (Object raw : rawMemories) {
            Object converted = switch (retrievalAlgorithm) {
                case "ReasoningBank" -> toReasoningBankRetrievedMemory(raw);
                case "ReMe", "RefCon", "DivCon", "Our" -> toReMeRetrievedMemory(raw);
                default -> toAceRetrievedMemory(raw);
            };
            if (converted != null) {
                normalized.add(converted);
            }
        }
        return normalized;
    }

    private List<Object> normalizeSummarizedMemories(List<?> rawMemories, String userId) {
        List<Object> normalized = new ArrayList<>();
        if (rawMemories == null) {
            return normalized;
        }

        for (Object raw : rawMemories) {
            Object converted = switch (summaryAlgorithm) {
                case "ReasoningBank" -> toReasoningBankMemory(raw, userId);
                case "ReMe", "RefCon", "DivCon", "Our" -> toReMeMemory(raw, userId);
                default -> toAceMemory(raw, userId);
            };
            if (converted != null) {
                normalized.add(converted);
            }
        }
        return normalized;
    }

    private ACERetrievedMemory toAceRetrievedMemory(Object raw) {
        if (raw instanceof ACERetrievedMemory aceRetrievedMemory) {
            return aceRetrievedMemory;
        }
        if (raw instanceof ACEMemory aceMemory) {
            return aceMemory.toRetrievedMemory();
        }
        if (raw instanceof VectorNode node) {
            return ACERetrievedMemory.fromVectorNode(node);
        }
        if (raw instanceof Map<?, ?>) {
            return ACERetrievedMemory.fromMap(SchemaUtils.mapValue(raw));
        }
        return null;
    }

    private ReasoningBankRetrievedMemory toReasoningBankRetrievedMemory(Object raw) {
        if (raw instanceof ReasoningBankRetrievedMemory reasoningBankRetrievedMemory) {
            return reasoningBankRetrievedMemory;
        }
        if (raw instanceof ReasoningBankMemory reasoningBankMemory) {
            List<ReasoningBankRetrievedMemory> items = reasoningBankMemory.toRetrievedMemories();
            return items.isEmpty() ? null : items.get(0);
        }
        if (raw instanceof VectorNode node) {
            return ReasoningBankRetrievedMemory.fromVectorNode(node);
        }
        if (raw instanceof Map<?, ?>) {
            return ReasoningBankRetrievedMemory.fromMap(SchemaUtils.mapValue(raw));
        }
        return null;
    }

    private ReMeRetrievedMemory toReMeRetrievedMemory(Object raw) {
        if (raw instanceof ReMeRetrievedMemory reMeRetrievedMemory) {
            return reMeRetrievedMemory;
        }
        if (raw instanceof ReMeMemory reMeMemory) {
            return reMeMemory.toRetrievedMemory();
        }
        if (raw instanceof VectorNode node) {
            return ReMeRetrievedMemory.fromVectorNode(node);
        }
        if (raw instanceof Map<?, ?>) {
            return ReMeRetrievedMemory.fromMap(SchemaUtils.mapValue(raw));
        }
        return null;
    }

    private ACEMemory toAceMemory(Object raw, String userId) {
        ACEMemory memory;
        if (raw instanceof ACEMemory aceMemory) {
            memory = aceMemory;
        } else if (raw instanceof VectorNode node) {
            memory = ACEMemory.fromVectorNode(node);
        } else if (raw instanceof ACERetrievedMemory aceRetrievedMemory) {
            memory = ACEMemory.fromMap(aceRetrievedMemory.toMap());
        } else if (raw instanceof Map<?, ?>) {
            Map<String, Object> payload = SchemaUtils.mapValue(raw);
            if (!payload.containsKey("content")) {
                payload.put("content", SchemaUtils.stringValue(payload.get("reflection"), payload.toString()));
            }
            memory = ACEMemory.fromMap(payload);
        } else {
            return null;
        }

        if (Objects.equals(memory.getWorkspaceId(), "default") && userId != null) {
            memory.setWorkspaceId(userId);
        }
        return memory;
    }

    private ReasoningBankMemory toReasoningBankMemory(Object raw, String userId) {
        ReasoningBankMemory memory;
        if (raw instanceof ReasoningBankMemory reasoningBankMemory) {
            memory = reasoningBankMemory;
        } else if (raw instanceof VectorNode node) {
            memory = ReasoningBankMemory.fromVectorNode(node);
        } else if (raw instanceof Map<?, ?>) {
            memory = ReasoningBankMemory.fromMap(SchemaUtils.mapValue(raw));
        } else {
            return null;
        }

        if (Objects.equals(memory.getWorkspaceId(), "default") && userId != null) {
            memory.setWorkspaceId(userId);
        }
        return memory;
    }

    private ReMeMemory toReMeMemory(Object raw, String userId) {
        ReMeMemory memory;
        if (raw instanceof ReMeMemory reMeMemory) {
            memory = reMeMemory;
        } else if (raw instanceof VectorNode node) {
            memory = ReMeMemory.fromVectorNode(node);
        } else if (raw instanceof ReMeRetrievedMemory reMeRetrievedMemory) {
            memory = ReMeMemory.fromMap(reMeRetrievedMemory.toMap());
        } else if (raw instanceof Map<?, ?>) {
            memory = ReMeMemory.fromMap(SchemaUtils.mapValue(raw));
        } else {
            return null;
        }

        if (Objects.equals(memory.getWorkspaceId(), "default") && userId != null) {
            memory.setWorkspaceId(userId);
        }
        return memory;
    }

    private Object decodeStoredMemory(VectorNode node) {
        String type = SchemaUtils.stringValue(node.getMetadata().get("type"), "");
        return switch (type) {
            case "ace_memory" -> ACEMemory.fromVectorNode(node);
            case "reasoning_bank_memory" -> ReasoningBankMemory.fromVectorNode(node);
            case "reme_memory" -> ReMeMemory.fromVectorNode(node);
            case "task_memory" -> TaskMemory.fromVectorNode(node);
            case "personal_memory" -> PersonalMemory.fromVectorNode(node);
            default -> node.toDict();
        };
    }

    private String formatMemoryString(List<?> memories) {
        if (memories == null || memories.isEmpty()) {
            return "";
        }

        StringBuilder builder = new StringBuilder();
        for (Object item : memories) {
            String formatted = switch (retrievalAlgorithm) {
                case "ReasoningBank" -> formatReasoningBankMemory(item);
                case "ReMe", "RefCon", "DivCon", "Our" -> formatReMeMemory(item);
                default -> formatAceMemory(item);
            };
            if (formatted == null || formatted.isBlank()) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append("\n\n");
            }
            builder.append(formatted);
        }
        return builder.toString();
    }

    private String formatAceMemory(Object item) {
        ACERetrievedMemory memory = toAceRetrievedMemory(item);
        if (memory == null) {
            return null;
        }
        return "[" + memory.getId() + "] helpful=" + memory.getHelpful()
                + " harmful=" + memory.getHarmful()
                + " neutral=" + memory.getNeutral()
                + "\nSection: " + memory.getSection()
                + "\nContent: " + memory.getContent();
    }

    private String formatReasoningBankMemory(Object item) {
        ReasoningBankRetrievedMemory memory = toReasoningBankRetrievedMemory(item);
        if (memory == null) {
            return null;
        }
        return "Title: " + memory.getTitle()
                + "\nDescription: " + memory.getDescription()
                + "\nContent: " + memory.getContent();
    }

    private String formatReMeMemory(Object item) {
        ReMeRetrievedMemory memory = toReMeRetrievedMemory(item);
        if (memory == null) {
            return null;
        }
        return "When to use: " + memory.getWhenToUse()
                + "\nContent: " + memory.getContent();
    }

    private void persistNodes(String userId, List<VectorNode> nodes) {
        if (persistenceHelper == null || nodes == null || nodes.isEmpty()) {
            return;
        }
        Map<String, Object> nodesDict = new LinkedHashMap<>();
        for (VectorNode node : nodes) {
            if (node != null) {
                nodesDict.put(node.getId(), node.toDict());
            }
        }
        if (!nodesDict.isEmpty()) {
            persistenceHelper.save(userId, persistenceAlgoName(summaryAlgorithm), nodesDict);
        }
    }

    static String persistenceAlgoName(String algorithm) {
        return switch (algorithm) {
            case "ReasoningBank" -> "rb";
            case "ReMe", "RefCon", "DivCon", "Our" -> "reme";
            default -> "ace";
        };
    }

    static String configString(String key, String defaultValue) {
        Object value = Config.get(key, defaultValue);
        return value == null ? defaultValue : String.valueOf(value);
    }

    static String configString(String configPath, String key, String defaultValue) {
        if (configPath == null || configPath.isBlank()) {
            return configString(key, defaultValue);
        }
        Object value = Config.get(Config.loadSnapshot(configPath, null), key, defaultValue);
        return value == null ? defaultValue : String.valueOf(value);
    }

    static int configInt(String key, int defaultValue) {
        Object value = Config.get(key, defaultValue);
        return SchemaUtils.intValue(value, defaultValue);
    }

    static int configInt(String configPath, String key, int defaultValue) {
        if (configPath == null || configPath.isBlank()) {
            return configInt(key, defaultValue);
        }
        return SchemaUtils.intValue(Config.get(Config.loadSnapshot(configPath, null), key, defaultValue), defaultValue);
    }

    static boolean configBoolean(String key, boolean isDefaultValue) {
        Object value = Config.get(key, isDefaultValue);
        Boolean isParsedValue = SchemaUtils.booleanValue(value);
        return isParsedValue == null ? isDefaultValue : isParsedValue.booleanValue();
    }

    static boolean configBoolean(String configPath, String key, boolean isDefaultValue) {
        if (configPath == null || configPath.isBlank()) {
            return configBoolean(key, isDefaultValue);
        }
        Boolean isParsedValue = SchemaUtils.booleanValue(
                Config.get(Config.loadSnapshot(configPath, null), key, isDefaultValue));
        return isParsedValue == null ? isDefaultValue : isParsedValue.booleanValue();
    }

    private Object createLlm(String model, String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return model;
        }
        return new HttpTaskMemoryLlm(model, apiBase, apiKey);
    }

    private Object createEmbeddingModel(String model, String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return model;
        }
        return new APIEmbedding(EmbeddingConfig.builder()
                .modelName(model)
                .baseUrl(apiBase)
                .apiKey(apiKey)
                .build());
    }

    private static final class HttpTaskMemoryLlm implements AceAsyncLlm, ReMeAsyncLlm,
            ReMeSummaryAsyncLlm, ReasoningBankAsyncLlm, MattsAsyncLlm {
        private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
                new com.fasterxml.jackson.databind.ObjectMapper();

        private final String model;
        private final String apiBase;
        private final String apiKey;
        private final HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .build();

        private HttpTaskMemoryLlm(String model, String apiBase, String apiKey) {
            this.model = model;
            this.apiBase = apiBase;
            this.apiKey = apiKey;
        }

        @Override
        public CompletableFuture<String> asyncGenerate(String prompt) {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("model", model);
            request.put("messages", List.of(Map.of("role", "user", "content", prompt)));
            return sendRequest(request);
        }

        @Override
        public CompletableFuture<String> asyncGenerate(String prompt, String systemPrompt) {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("model", model);
            request.put("messages", List.of(
                    Map.of("role", "system", "content", systemPrompt == null ? "" : systemPrompt),
                    Map.of("role", "user", "content", prompt)
            ));
            return sendRequest(request);
        }

        @Override
        public CompletableFuture<String> asyncGenerate(String prompt, double temperature) {
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("model", model);
            request.put("temperature", temperature);
            request.put("messages", List.of(Map.of("role", "user", "content", prompt)));
            return sendRequest(request);
        }

        private CompletableFuture<String> sendRequest(Map<String, Object> request) {
            try {
                HttpRequest httpRequest = HttpRequest.newBuilder()
                        .uri(URI.create(trimTrailingSlash(apiBase) + "/chat/completions"))
                        .timeout(Duration.ofSeconds(120))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request)))
                        .build();
                return client.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofString())
                        .thenApply(response -> {
                            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                                throw new CompletionException(new IllegalStateException(
                                        "task memory LLM request failed: HTTP " + response.statusCode()));
                            }
                            try {
                                com.fasterxml.jackson.databind.JsonNode root = JSON.readTree(response.body());
                                com.fasterxml.jackson.databind.JsonNode content = root.path("choices")
                                        .path(0).path("message").path("content");
                                return content.isMissingNode() || content.isNull() ? "" : content.asText("");
                            } catch (java.io.IOException error) {
                                throw new CompletionException(error);
                            }
                        });
            } catch (java.io.IOException error) {
                return CompletableFuture.failedFuture(error);
            }
        }

        private static String trimTrailingSlash(String value) {
            String result = value == null ? "" : value.strip();
            while (result.endsWith("/")) {
                result = result.substring(0, result.length() - 1);
            }
            return result;
        }
    }

    static List<Object> contextList(RuntimeContext context, String key) {
        Object value = context == null ? null : context.get(key, List.of());
        if (value instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        return new ArrayList<>();
    }

    static String contextString(RuntimeContext context, String key, String defaultValue) {
        Object value = context == null ? null : context.get(key, defaultValue);
        return value == null ? defaultValue : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> payloadMap(Object value) {
        Object payload = SchemaUtils.toPayload(value);
        if (payload instanceof Map<?, ?> map) {
            return new LinkedHashMap<>((Map<String, Object>) map);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("value", payload);
        return result;
    }

    static List<Double> defaultEmbeddingFor(String value) {
        int dimensions = 32;
        double[] dense = new double[dimensions];
        String normalized = value != null ? value.toLowerCase(Locale.ROOT) : "";
        String[] tokens = normalized.split("[^a-z0-9]+");
        int previousSlot = -1;

        for (String token : tokens) {
            if (token.isBlank()) {
                continue;
            }
            int slot = Math.floorMod(token.hashCode(), dimensions);
            dense[slot] += 1.0d;
            if (previousSlot >= 0) {
                dense[(previousSlot + slot) % dimensions] += 0.25d;
            }
            previousSlot = slot;
        }

        if (Arrays.stream(dense).allMatch(component -> component == 0.0d)) {
            dense[0] = 1.0d;
        }

        List<Double> result = new ArrayList<>(dimensions);
        for (double component : dense) {
            result.add(component);
        }
        return result;
    }
}
