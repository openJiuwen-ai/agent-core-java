/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.kvcache.KVCacheSubagentLifecycle;
import com.openjiuwen.harness.subagent_runtime.model.SubagentActivity;
import com.openjiuwen.harness.subagent_runtime.model.SubagentMessage;
import com.openjiuwen.harness.subagent_runtime.model.UserInputOp;
import com.openjiuwen.harness.subagent_runtime.project.TurnOutputAggregator;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Creates, indexes and tears down subagent instances for one parent session.
 *
 * <p>Mirrors {@code SubagentSessionManager} in
 * {@code openjiuwen/harness/subagent_runtime/session_manager.py}. Each created instance gets its
 * own turn-session factory (see {@link SubagentSessions}) and the hooks that translate instance
 * callbacks into the control layer's status, activity and transcript handlers.</p>
 *
 * @since 0.1.19
 */
public final class SubagentSessionManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(SubagentSessionManager.class);

    /** Bound on the wait for a KV cache prepare/finish step so a stuck cache never wedges a turn. */
    private static final long KVC_WAIT_SECONDS = 30L;

    private final DeepAgent parentAgent;
    private final SubagentRuntimeConfig config;
    private final Semaphore runningSemaphore;
    private final ExecutorService workerPool;
    private final ExecutorService turnPool;
    private final StatusChangeHandler statusChangeHandler;
    private final Consumer<SubagentActivity> activityHandler;
    private final Consumer<SubagentMessage> transcriptHandler;

    private volatile TurnProjectors projectors;

    private final Map<String, SubagentInstance> instances = new ConcurrentHashMap<>();
    /**
     * Insertion order of the indexed ids, so {@link #listIds()} mirrors Python's ordered dict
     * iteration even though the lookup map is a hash map.
     */
    private final Deque<String> insertionOrder = new ConcurrentLinkedDeque<>();

    private volatile AgentSessionApi parentSession;

    /**
     * Creates a manager bound to one parent session.
     *
     * @param parentAgent parent DeepAgent used to spawn subagent agents
     * @param config runtime configuration
     * @param runningSemaphore shared concurrency limiter for running turns
     * @param workerPool pool running each instance's serial op loop
     * @param turnPool pool running the actual turns
     * @param parentSession parent product session, may be {@code null}
     * @param statusChangeHandler notified after every published status, may be {@code null}
     * @param activityHandler receives projected activities, may be {@code null}
     * @param transcriptHandler receives transcript messages, may be {@code null}
     * @param projectors chunk projection seam, {@link TurnProjectors#none()} when null
     */
    public SubagentSessionManager(DeepAgent parentAgent, SubagentRuntimeConfig config,
            Semaphore runningSemaphore, ExecutorService workerPool, ExecutorService turnPool,
            AgentSessionApi parentSession, StatusChangeHandler statusChangeHandler,
            Consumer<SubagentActivity> activityHandler, Consumer<SubagentMessage> transcriptHandler,
            TurnProjectors projectors) {
        this.parentAgent = parentAgent;
        this.config = config == null ? SubagentRuntimeConfig.defaults() : config;
        this.runningSemaphore = runningSemaphore == null ? new Semaphore(Integer.MAX_VALUE) : runningSemaphore;
        this.workerPool = workerPool;
        this.turnPool = turnPool;
        this.parentSession = parentSession;
        this.statusChangeHandler = statusChangeHandler;
        this.activityHandler = activityHandler;
        this.transcriptHandler = transcriptHandler;
        this.projectors = projectors == null ? TurnProjectors.none() : projectors;
    }

    /**
     * Rebind the live parent session for the same session id.
     *
     * @param session new parent session, may be {@code null}
     */
    public void setParentSession(AgentSessionApi session) {
        this.parentSession = session;
    }

    /**
     * Replaces the chunk projection seam.
     *
     * @param projectors projector set, the no-op set when {@code null}
     */
    public void setTurnProjectors(TurnProjectors projectors) {
        this.projectors = projectors == null ? TurnProjectors.none() : projectors;
    }

    /**
     * Creates a subagent instance and starts its serial op loop.
     *
     * @param subagentType resolved subagent type name
     * @param subagentId subagent (sub-session) id
     * @param parentSessionId owning parent session id
     * @param displayName resolved display name
     * @param role resolved role
     * @return live instance
     * @throws RuntimeException when the subagent agent cannot be created
     */
    public SubagentInstance create(String subagentType, String subagentId, String parentSessionId,
            String displayName, String role) {
        DeepAgent subagent = parentAgent == null ? null : parentAgent.createSubagent(subagentType, subagentId);
        Object card = subagent == null ? null : subagent.getCard();
        if (subagent == null) {
            throw SubagentErrors.runtimeError("cannot create subagent agent: type=" + subagentType
                    + " subagent_id=" + subagentId);
        }
        boolean affinity = KVCacheSubagentLifecycle.affinityEnabled(parentAgent);
        AgentSessionApi boundParent = parentSession;
        Supplier<AgentSessionApi> sessionFactory = () -> SubagentSessions.buildTurnSession(
                parentSession, subagentId, card,
                SubagentSessions.buildTurnEnvs(parentSession, parentSessionId, affinity));

        SubagentInstance[] holder = new SubagentInstance[1];
        SubagentInstance.Hooks hooks = buildHooks(subagentType, subagentId, affinity, holder);

        SubagentInstanceParams params = SubagentInstanceParams.builder()
                .subagentId(subagentId)
                .subagentType(subagentType)
                .displayName(displayName)
                .role(role)
                .parentSessionId(parentSessionId)
                .parentSession(boundParent)
                .agent(subagent)
                .sessionFactory(sessionFactory)
                .runningSemaphore(runningSemaphore)
                .workerPool(workerPool)
                .turnPool(turnPool)
                .turnTimeoutMillis(config.turnTimeoutMs())
                .includeParentSessionId(affinity)
                .build();
        SubagentInstance instance = new SubagentInstance(params, hooks);
        holder[0] = instance;
        instance.startWorker();
        instances.put(subagentId, instance);
        synchronized (insertionOrder) {
            if (!insertionOrder.contains(subagentId)) {
                insertionOrder.addLast(subagentId);
            }
        }
        return instance;
    }

    /**
     * Looks up a live instance.
     *
     * @param subagentId instance id
     * @return live instance, or {@code null} when unknown
     */
    public SubagentInstance find(String subagentId) {
        return subagentId == null ? null : instances.get(subagentId);
    }

    /**
     * Looks up a live instance or fails.
     *
     * @param subagentId instance id
     * @return live instance
     * @throws RuntimeException with {@code DEEPAGENT_SUBAGENT_NOT_FOUND} when unknown
     */
    public SubagentInstance get(String subagentId) {
        SubagentInstance instance = find(subagentId);
        if (instance == null) {
            throw SubagentErrors.notFound(subagentId);
        }
        return instance;
    }

    /**
     * Removes an instance from the index without waiting for its worker to exit.
     *
     * <p>Lets the caller shut the instance down outside its own lock, so a slow worker exit never
     * blocks the control layer.</p>
     *
     * @param subagentId instance id
     * @return removed instance, or {@code null} when unknown
     */
    public SubagentInstance detach(String subagentId) {
        if (subagentId == null) {
            return null;
        }
        SubagentInstance instance = instances.remove(subagentId);
        synchronized (insertionOrder) {
            insertionOrder.remove(subagentId);
        }
        return instance;
    }

    /**
     * Removes an instance from the index and shuts it down.
     *
     * @param subagentId instance id
     * @param reason close reason
     * @return removed instance, or {@code null} when unknown
     */
    public SubagentInstance remove(String subagentId, String reason) {
        SubagentInstance instance = detach(subagentId);
        if (instance == null) {
            return null;
        }
        instance.shutdown(reason == null || reason.isBlank() ? "manual" : reason);
        return instance;
    }

    /**
     * Lists every indexed instance id.
     *
     * @return snapshot of the ids, in creation order
     */
    public List<String> listIds() {
        synchronized (insertionOrder) {
            List<String> ids = new ArrayList<>(insertionOrder.size());
            for (String id : insertionOrder) {
                if (instances.containsKey(id)) {
                    ids.add(id);
                }
            }
            return ids;
        }
    }

    /**
     * Rebuilds an instance whose conversation history is restored by the session pre-run.
     *
     * @param subagentType resolved subagent type name
     * @param subagentId subagent (sub-session) id
     * @param parentSessionId owning parent session id
     * @param displayName resolved display name
     * @param role resolved role
     * @return live instance, the existing one when it is still open
     * @throws RuntimeException with {@code DEEPAGENT_SUBAGENT_NOT_FOUND} when no checkpoint exists
     */
    public SubagentInstance restore(String subagentType, String subagentId, String parentSessionId,
            String displayName, String role) {
        SubagentInstance existing = find(subagentId);
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        Checkpointer checkpointer = CheckpointerFactory.getCheckpointer();
        if (checkpointer == null || !checkpointer.sessionExists(subagentId)) {
            throw SubagentErrors.notFound(subagentId);
        }
        return create(subagentType, subagentId, parentSessionId, displayName, role);
    }

    private SubagentInstance.Hooks buildHooks(String subagentType, String subagentId, boolean affinity,
            SubagentInstance[] holder) {
        boolean hasProjectionHandlers = activityHandler != null || transcriptHandler != null;
        return new SubagentInstance.Hooks() {
            @Override
            public void onChunk(Object chunk) {
                if (!hasProjectionHandlers) {
                    return;
                }
                String taskId = currentTaskId();
                List<SubagentActivity> activities = projectors.projectActivities(subagentId, taskId, chunk);
                if (activityHandler != null) {
                    for (SubagentActivity activity : activities) {
                        activityHandler.accept(activity);
                    }
                }
                if (transcriptHandler != null) {
                    SubagentMessage message = projectors.projectTranscript(subagentId, taskId, chunk);
                    if (message != null) {
                        transcriptHandler.accept(message);
                    }
                }
            }

            @Override
            public void onTurnStart(AgentSessionApi turnSession) {
                if (!affinity) {
                    return;
                }
                awaitQuietly(KVCacheSubagentLifecycle.prepareSubagent(parentAgent, turnSession, subagentType),
                        "prepare");
            }

            @Override
            public void onTurnFinished(AgentSessionApi turnSession, boolean succeeded) {
                if (!affinity) {
                    return;
                }
                awaitQuietly(KVCacheSubagentLifecycle.finishSubagent(parentAgent, turnSession, subagentType,
                        succeeded), "finish");
            }

            @Override
            public void onStatusChanged(SubagentStatus status) {
                if (statusChangeHandler != null) {
                    statusChangeHandler.onStatusChanged(subagentId, status);
                }
            }

            @Override
            public void onTurnStreamStart(UserInputOp op) {
                projectors.beginTurn(subagentId, op.taskId(), op.query());
                if (transcriptHandler == null) {
                    return;
                }
                SubagentMessage message = projectors.beginTranscript(subagentId, op.taskId(), op.query());
                if (message != null) {
                    transcriptHandler.accept(message);
                }
            }

            @Override
            public void onTurnStreamEnd(UserInputOp op, TurnOutputAggregator aggregator) {
                if (activityHandler != null) {
                    for (SubagentActivity activity : projectors.flushActivities(subagentId, op.taskId())) {
                        activityHandler.accept(activity);
                    }
                }
                if (transcriptHandler == null) {
                    return;
                }
                SubagentMessage message = projectors.endTranscript(subagentId, op.taskId(), aggregator);
                if (message != null) {
                    transcriptHandler.accept(message);
                }
            }

            private String currentTaskId() {
                SubagentInstance instance = holder[0];
                String taskId = instance == null ? null : instance.currentTaskId();
                return taskId == null ? "" : taskId;
            }
        };
    }

    private static void awaitQuietly(CompletableFuture<Boolean> future, String stage) {
        if (future == null) {
            return;
        }
        try {
            future.get(KVC_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warn("[SubagentSessionManager] KV cache {} interrupted", stage);
        } catch (Exception e) {
            LOGGER.warn("[SubagentSessionManager] KV cache {} failed: {}", stage, e.toString());
        }
    }

    /**
     * Notified after an instance publishes a status, with the instance id of the owner.
     */
    public interface StatusChangeHandler {
        /**
         * Handles one status change.
         *
         * @param subagentId instance id
         * @param status newly published status
         */
        void onStatusChanged(String subagentId, SubagentStatus status);
    }

    /**
     * Chunk projection seam implemented by the projector layer.
     *
     * <p>The runtime core stays free of projection rules: every {@code project*} method returns an
     * empty result by default, so an instance without projectors simply emits no activity or
     * transcript events.</p>
     */
    public interface TurnProjectors {

        /**
         * Resets the per-turn projection state.
         *
         * @param subagentId instance id
         * @param taskId task id of the turn
         * @param query user query of the turn
         */
        default void beginTurn(String subagentId, String taskId, String query) {
        }

        /**
         * Projects one streamed chunk into activities.
         *
         * @param subagentId instance id
         * @param taskId task id of the turn
         * @param chunk streamed chunk
         * @return projected activities, empty by default
         */
        default List<SubagentActivity> projectActivities(String subagentId, String taskId, Object chunk) {
            return List.of();
        }

        /**
         * Flushes pending activity tails at the end of a turn.
         *
         * @param subagentId instance id
         * @param taskId task id of the turn
         * @return projected activities, empty by default
         */
        default List<SubagentActivity> flushActivities(String subagentId, String taskId) {
            return List.of();
        }

        /**
         * Opens the transcript of a turn.
         *
         * @param subagentId instance id
         * @param taskId task id of the turn
         * @param query user query of the turn
         * @return user message, or {@code null} by default
         */
        default SubagentMessage beginTranscript(String subagentId, String taskId, String query) {
            return null;
        }

        /**
         * Projects one streamed chunk into a transcript message.
         *
         * @param subagentId instance id
         * @param taskId task id of the turn
         * @param chunk streamed chunk
         * @return message, or {@code null} by default
         */
        default SubagentMessage projectTranscript(String subagentId, String taskId, Object chunk) {
            return null;
        }

        /**
         * Closes the transcript of a turn.
         *
         * @param subagentId instance id
         * @param taskId task id of the turn
         * @param aggregator turn output aggregator
         * @return final message, or {@code null} by default
         */
        default SubagentMessage endTranscript(String subagentId, String taskId, TurnOutputAggregator aggregator) {
            return null;
        }

        /**
         * Returns the no-op projector set.
         *
         * @return projector set that projects nothing
         */
        static TurnProjectors none() {
            return new TurnProjectors() {
            };
        }
    }
}
