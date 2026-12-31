/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.kvcache.KVCacheSubagentLifecycle;
import com.openjiuwen.harness.subagent_runtime.events.ActivityEmitter;
import com.openjiuwen.harness.subagent_runtime.events.SubagentEventDispatcher;
import com.openjiuwen.harness.subagent_runtime.events.SubagentStatusEvents;
import com.openjiuwen.harness.subagent_runtime.events.TranscriptEmitter;
import com.openjiuwen.harness.subagent_runtime.project.SubagentTurnProjectors;
import com.openjiuwen.harness.subagent_runtime.model.ResumeResult;
import com.openjiuwen.harness.subagent_runtime.model.SpawnResult;
import com.openjiuwen.harness.subagent_runtime.model.SubagentActivity;
import com.openjiuwen.harness.subagent_runtime.model.SubagentMessage;
import com.openjiuwen.harness.subagent_runtime.model.SubagentMetadata;
import com.openjiuwen.harness.subagent_runtime.model.SubagentMetadataBuildParams;
import com.openjiuwen.harness.subagent_runtime.model.SubagentPresentation;
import com.openjiuwen.harness.subagent_runtime.model.SubagentRecord;
import com.openjiuwen.harness.subagent_runtime.model.SubagentSnapshot;
import com.openjiuwen.harness.subagent_runtime.model.SubagentTurn;
import com.openjiuwen.harness.subagent_runtime.model.UserInputOp;
import com.openjiuwen.harness.subagent_runtime.model.WaitResult;
import com.openjiuwen.harness.subagent_runtime.status.StatusReceiver;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;
import com.openjiuwen.harness.subagent_runtime.status.SubagentStatusKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Parent-session orchestration facade for subagent spawn, wait, send-input, close and resume.
 *
 * <p>Mirrors {@code SubagentControl} in {@code openjiuwen/harness/subagent_runtime/control.py}.
 * Every orchestration entry except {@link #waitFor(List, Long)} returns without waiting for a turn;
 * the only blocking points are {@code waitFor} and the shutdown of an evicted instance.</p>
 *
 * <p>Locking follows the repository rule {@code Control -> Registry -> Instance -> ops}: the
 * control keeps one monitor ({@link #stateLock}) guarding its own bookkeeping maps and never calls
 * {@code instance.shutdown()} or {@code parentSession.commit()} while holding it.</p>
 *
 * @since 0.1.19
 */
public final class SubagentControl implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(SubagentControl.class);

    private static final int TASK_DESCRIPTION_MAX_LEN = 2000;
    private static final String REASON_MANUAL = "manual";
    private static final String REASON_EVICTED = "evicted";
    private static final String REASON_PARENT_ENDED = "parent_ended";
    private static final String REASON_SPAWN_FAILED = "spawn_failed";
    private static final String STATUS_LIVE_INSTANCE_MESSAGE =
            "Instance is already live; use subagent_send_input directly.";
    private static final long QUIESCE_POLL_MILLIS = 20L;

    private final DeepAgent parentAgent;
    private final String parentSessionId;
    private final SubagentRuntimeConfig config;
    private final SubagentRegistry registry;
    private final Semaphore runningSemaphore;
    private final ExecutorService workerPool;
    private final ExecutorService turnPool;
    private final SubagentSessionManager manager;
    private final SubagentEventDispatcher dispatcher;
    private final ActivityEmitter activityEmitter;
    private final TranscriptEmitter transcriptEmitter;
    /** The projector registry this control built; kept so a removed instance stops being tracked. */
    private final SubagentTurnProjectors projectors;

    private final ReentrantLock stateLock = new ReentrantLock();
    private final Condition statusChanged = stateLock.newCondition();

    private final Map<String, SubagentRecord> closedRecords = new LinkedHashMap<>();
    private final Map<String, List<SubagentTurn>> turns = new LinkedHashMap<>();
    private final Map<String, Integer> turnSeq = new LinkedHashMap<>();
    private final Map<String, Deque<SubagentActivity>> activities = new LinkedHashMap<>();
    private final Map<String, Integer> activitySeq = new LinkedHashMap<>();
    private final Set<GateKey> activityReady = new LinkedHashSet<>();
    /**
     * Gates whose running status update is claimed by a thread. The claim happens under
     * {@link #stateLock} before the update is emitted, so the spawn thread and the worker thread
     * cannot both report the same turn as running (Python is single threaded and needs no claim).
     */
    private final Set<GateKey> runningAnnounced = new LinkedHashSet<>();
    private final Map<GateKey, List<SubagentActivity>> pendingActivities = new LinkedHashMap<>();

    private boolean hydrated;
    private String mergedRecordsMarker;
    private volatile AgentSessionApi parentSession;
    private volatile boolean closed;

    /**
     * Creates a control bound to one parent session.
     *
     * @param parentAgent parent DeepAgent used to spawn subagent agents
     * @param parentSessionId owning parent session id
     * @param config runtime configuration, defaults when {@code null}
     * @param parentSession parent product session, may be {@code null}
     */
    public SubagentControl(DeepAgent parentAgent, String parentSessionId, SubagentRuntimeConfig config,
            AgentSessionApi parentSession) {
        this.parentAgent = parentAgent;
        this.parentSessionId = parentSessionId == null ? "" : parentSessionId;
        this.config = config == null ? SubagentRuntimeConfig.defaults() : config;
        this.parentSession = parentSession;
        this.registry = new SubagentRegistry(this.config);
        this.runningSemaphore = new Semaphore(Math.max(1, this.config.maxConcurrentRunning()));
        this.workerPool = SubagentExecutors.workerPool(this.config.maxSubagents());
        this.turnPool = SubagentExecutors.turnPool(Math.max(1, this.config.maxConcurrentRunning()));
        this.dispatcher = new SubagentEventDispatcher(() -> this.parentSession, this.parentSessionId,
                this.config.activityQueueSize());
        this.activityEmitter = new ActivityEmitter(this.dispatcher);
        this.transcriptEmitter = new TranscriptEmitter(this.dispatcher, this.config);
        this.projectors = new SubagentTurnProjectors(this.config, this.parentSessionId,
                this.config.enableActivityStream(), this.config.enableTranscriptStream());
        this.manager = new SubagentSessionManager(parentAgent, this.config, runningSemaphore, workerPool,
                turnPool, parentSession, this::handleInstanceStatusChanged,
                this.config.enableActivityStream() ? this::handleActivity : null,
                this.config.enableTranscriptStream() ? this::handleTranscriptMessage : null,
                this.projectors);
    }

    /**
     * Replaces the chunk projection seam.
     *
     * <p>Lets the projector layer plug its activity/transcript projectors in without the runtime
     * core depending on them.</p>
     *
     * @param projectors projector set, reset to "project nothing" when {@code null}
     */
    public void setTurnProjectors(SubagentSessionManager.TurnProjectors projectors) {
        manager.setTurnProjectors(projectors);
    }

    /**
     * Returns the ordered event dispatcher this control writes its parent-stream events through.
     *
     * @return dispatcher owning the single parent-stream writer thread
     */
    public SubagentEventDispatcher eventDispatcher() {
        return dispatcher;
    }

    // ---------------------------------------------------------------- orchestration

    /**
     * Creates a subagent instance and enqueues its first turn.
     *
     * <p>Returns as soon as the instance is created and the op is queued: the returned status is
     * the instance status at that moment, never the turn result.</p>
     *
     * @param subagentType resolved subagent type name
     * @param query task query sent to the subagent
     * @param subagentId explicit instance id, generated when {@code null}
     * @param displayName explicit display name, resolved from the agent card when {@code null}
     * @param role explicit role, resolved from the agent card when {@code null}
     * @return spawn result carrying instance id, task id and current status
     */
    public SpawnResult spawn(String subagentType, String query, String subagentId, String displayName,
            String role) {
        boolean sticky = KVCacheSubagentLifecycle.isStickySubagentType(subagentType);
        String sid = subagentId == null || subagentId.isBlank()
                ? SubagentIds.buildSubagentId(parentSessionId, subagentType, sticky)
                : subagentId;
        SubagentInstance existing = manager.find(sid);
        if (existing != null && !existing.isClosed()) {
            throw SubagentErrors.runtimeError("subagent already live: " + sid
                    + "; use subagent_wait to collect its result");
        }

        String taskId = SubagentIds.newTaskId();
        SubagentPresentation presentation = resolveSpawnPresentation(subagentType, displayName, role);
        String taskDescription = truncateTaskDescription(query);
        SpawnReservation reservation = acquireSlot();

        SubagentInstance instance;
        try {
            instance = manager.create(subagentType, sid, parentSessionId, presentation.displayName(),
                    presentation.role());
            reservation.commit(new SubagentMetadataBuildParams(sid, subagentType, taskId,
                    presentation.displayName(), presentation.role(), taskDescription)
                    .toMetadata(parentSessionId));
        } catch (RuntimeException e) {
            reservation.rollback();
            throw e;
        }

        try {
            instance.enqueue(new UserInputOp(query, taskId));
        } catch (RuntimeException e) {
            manager.remove(sid, REASON_SPAWN_FAILED);
            registry.release(sid);
            throw e;
        }

        registry.touch(sid);
        prepareTurnActivityGate(sid, taskId);
        emitRunningForTurn(sid, taskId);
        return new SpawnResult(sid, taskId, instance.agentStatus());
    }

    /**
     * Blocks until every requested instance reaches a final status or the timeout expires.
     *
     * <p>Instances are waited for sequentially under one shared deadline; each instance is advanced
     * by its own worker thread, so waiting for one never blocks another.</p>
     *
     * @param subagentIds ids to wait for, duplicates ignored
     * @param timeoutMs maximum total wait, clamped by {@link SubagentRuntimeConfig#clampWaitTimeoutMs}
     * @return statuses, completed answers, output files and whether the wait timed out
     */
    public WaitResult waitFor(List<String> subagentIds, Long timeoutMs) {
        long timeout = SubagentRuntimeConfig.clampWaitTimeoutMs(timeoutMs);
        long deadlineNanos = System.nanoTime() + timeout * 1_000_000L;
        List<String> targets = dedupe(subagentIds);

        Map<String, SubagentStatus> statuses = new LinkedHashMap<>();
        for (String sid : targets) {
            SubagentInstance instance = manager.find(sid);
            if (instance == null) {
                statuses.put(sid, SubagentStatus.notFound());
                continue;
            }
            registry.touch(sid);
            StatusReceiver receiver = instance.subscribeStatus();
            SubagentStatus current = receiver.current();
            if (current.isFinal() && !instance.hasPendingWork()) {
                statuses.put(sid, current);
                continue;
            }
            statuses.put(sid, receiver.waitForFinal(remainingMillis(deadlineNanos)));
        }

        boolean timedOut = statuses.values().stream().anyMatch(status -> !status.isFinal());
        Map<String, String> results = new LinkedHashMap<>();
        Map<String, String> outputFiles = new LinkedHashMap<>();
        for (String sid : targets) {
            SubagentStatus status = statuses.get(sid);
            if (status == null || status.kind() != SubagentStatusKind.COMPLETED) {
                continue;
            }
            SubagentInstance instance = manager.find(sid);
            if (instance != null && instance.lastOutput() != null && !instance.lastOutput().isEmpty()) {
                results.put(sid, instance.lastOutput());
            }
            SubagentTurn turn = latestAnsweredTurn(sid);
            if (turn != null && turn.outputFile() != null && !turn.outputFile().isBlank()) {
                outputFiles.put(sid, turn.outputFile());
            }
        }
        return new WaitResult(statuses, results, outputFiles, timedOut);
    }

    /**
     * Enqueues follow-up input and returns the new task id without blocking.
     *
     * @param subagentId live instance id
     * @param query follow-up query
     * @param interrupt whether to cancel the turn that is currently running
     * @return new task id
     */
    public String sendInput(String subagentId, String query, boolean interrupt) {
        SubagentInstance instance = manager.find(subagentId);
        if (instance == null || instance.isClosed()) {
            throw SubagentErrors.runtimeError("subagent closed or not found: " + subagentId
                    + "; call subagent_resume first");
        }
        if (interrupt) {
            instance.interrupt();
        }
        String taskId = SubagentIds.newTaskId();
        instance.enqueue(new UserInputOp(query, taskId));
        instance.publishStatus(SubagentStatus.pendingInit());
        registry.touch(subagentId);
        SubagentMetadata metadata = registry.findMetadata(subagentId);
        if (metadata != null) {
            metadata.setCurrentTaskId(taskId);
            metadata.setTaskDescription(truncateTaskDescription(query));
            metadata.setUpdatedAtMs(System.currentTimeMillis());
        }
        prepareTurnActivityGate(subagentId, taskId);
        emitRunningForTurn(subagentId, taskId);
        return taskId;
    }

    /**
     * Closes one live instance and frees its quota slot.
     *
     * @param subagentId live instance id
     * @param reason close reason recorded on the closed record
     * @return status the instance had before being closed
     * @throws RuntimeException when the instance does not exist or is still {@code RUNNING}
     */
    public SubagentStatus close(String subagentId, String reason) {
        SubagentInstance instance = manager.get(subagentId);
        SubagentStatus previous = instance.agentStatus();
        if (previous.kind() == SubagentStatusKind.RUNNING) {
            throw SubagentErrors.runtimeError("cannot close running subagent: " + subagentId);
        }
        evictFromMemory(subagentId, reason == null || reason.isBlank() ? REASON_MANUAL : reason, true);
        return previous;
    }

    /**
     * Restores a closed or evicted instance from the checkpointer.
     *
     * @param subagentId instance id recorded under this parent session
     * @return resume result; {@code restored} is {@code false} when the instance is still live
     */
    public ResumeResult resume(String subagentId) {
        SubagentInstance existing = manager.find(subagentId);
        if (existing != null && !existing.isClosed()) {
            SubagentStatus status = finalizeResumeIdle(subagentId, existing);
            return new ResumeResult(status, false, STATUS_LIVE_INSTANCE_MESSAGE);
        }
        SubagentRecord record = closedRecord(subagentId);
        if (record == null) {
            mergePersistedRecords();
            record = closedRecord(subagentId);
        }
        if (record == null) {
            throw SubagentErrors.notFound(subagentId);
        }
        Checkpointer checkpointer = CheckpointerFactory.getCheckpointer();
        if (checkpointer == null || !checkpointer.sessionExists(subagentId)) {
            throw SubagentErrors.notFound(subagentId);
        }

        SpawnReservation reservation = acquireSlot();
        SubagentInstance restored;
        try {
            restored = manager.restore(record.subagentType(), subagentId, parentSessionId,
                    record.displayName(), record.role());
            reservation.commit(buildMetadataFromRecord(record, null));
        } catch (RuntimeException e) {
            reservation.rollback();
            throw e;
        }
        removeClosedRecord(subagentId);
        if (restored == null) {
            return new ResumeResult(SubagentStatus.pendingInit(), true);
        }
        return new ResumeResult(finalizeResumeIdle(subagentId, restored), true);
    }

    /**
     * Force-closes every live instance regardless of its status.
     *
     * @param reason close reason recorded on the closed records
     * @return ids that were closed, in index order
     */
    public List<String> cancelAll(String reason) {
        String effectiveReason = reason == null || reason.isBlank() ? REASON_PARENT_ENDED : reason;
        List<String> closedIds = new ArrayList<>();
        for (String sid : new ArrayList<>(manager.listIds())) {
            try {
                evictFromMemory(sid, effectiveReason, false);
            } catch (RuntimeException e) {
                LOGGER.warn("[SubagentControl] cancelAll failed: subagent_id={} error={}", sid, e.toString());
                registry.release(sid);
            }
            closedIds.add(sid);
        }
        persist();
        return closedIds;
    }

    // ---------------------------------------------------------------- queries / exposure

    /**
     * Returns the status of one instance, {@code NOT_FOUND} when unknown.
     *
     * @param subagentId instance id
     * @return current status
     */
    public SubagentStatus getStatus(String subagentId) {
        SubagentInstance instance = manager.find(subagentId);
        if (instance == null) {
            return SubagentStatus.notFound();
        }
        return instance.agentStatus();
    }

    /**
     * Subscribes to the status channel of a live instance.
     *
     * @param subagentId instance id
     * @return new receiver
     * @throws RuntimeException when the instance does not exist
     */
    public StatusReceiver subscribeStatus(String subagentId) {
        return manager.get(subagentId).subscribeStatus();
    }

    /**
     * Lists live metadata ordered by creation time.
     *
     * @return live metadata snapshot
     */
    public List<SubagentMetadata> listLive() {
        return registry.listLive();
    }

    /**
     * Returns the quota usage of this parent session.
     *
     * @return map with {@code used} and {@code max}
     */
    public Map<String, Integer> capacity() {
        Map<String, Integer> capacity = new LinkedHashMap<>();
        capacity.put("used", registry.count());
        capacity.put("max", config.maxSubagents());
        return capacity;
    }

    /**
     * Returns one subagent's external status payload.
     *
     * @param subagentId instance id
     * @return payload, or {@code null} when the id was never registered
     */
    public Map<String, Object> describeOne(String subagentId) {
        SubagentMetadata metadata = registry.findMetadata(subagentId);
        SubagentInstance instance = manager.find(subagentId);
        if (metadata == null && instance == null) {
            SubagentRecord record = closedRecord(subagentId);
            if (record == null) {
                return null;
            }
            return closedRecordToPayload(record);
        }
        SubagentStatus status = instance == null ? SubagentStatus.notFound() : instance.agentStatus();
        if (metadata == null) {
            return SubagentStatusEvents.buildUpdatedPayload(subagentId,
                    instance.subagentType(), instance.displayName(), instance.role(), parentSessionId,
                    "", 0.0, 0.0, null, status, instance.revision());
        }
        return metadataToPayload(metadata, status, instance == null ? 0 : instance.revision());
    }

    /**
     * Returns external status payloads for every live subagent.
     *
     * @return live payloads, ordered by creation time
     */
    public List<Map<String, Object>> describeLive() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (SubagentMetadata metadata : registry.listLive()) {
            SubagentInstance instance = manager.find(metadata.getSubagentId());
            if (instance == null) {
                continue;
            }
            rows.add(metadataToPayload(metadata, instance.agentStatus(), instance.revision()));
        }
        return rows;
    }

    /**
     * Returns external status payloads for every closed subagent resumable via {@link #resume}.
     *
     * @return closed payloads
     */
    public List<Map<String, Object>> describeClosed() {
        List<SubagentRecord> records = closedSnapshot();
        List<Map<String, Object>> rows = new ArrayList<>(records.size());
        for (SubagentRecord record : records) {
            rows.add(closedRecordToPayload(record));
        }
        return rows;
    }

    /**
     * Returns the unified list view separating live and closed subagents.
     *
     * @return map with {@code capacity}, {@code subagents} (live alias), {@code live_subagents},
     *         {@code closed_subagents} and {@code summary}
     */
    public Map<String, Object> describeList() {
        mergePersistedRecords();
        List<Map<String, Object>> live = describeLive();
        List<Map<String, Object>> closedRows = describeClosed();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("live_count", live.size());
        summary.put("closed_count", closedRows.size());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("capacity", capacity());
        // Kept for callers predating live_subagents; new callers should read live_subagents.
        view.put("subagents", live);
        view.put("live_subagents", live);
        view.put("closed_subagents", closedRows);
        view.put("summary", summary);
        return view;
    }

    /**
     * Pushes one subagent status update to the parent session stream.
     *
     * @param subagentId instance id
     * @param session target session, the bound parent session when {@code null}
     */
    public void emitStatusUpdate(String subagentId, AgentSessionApi session) {
        AgentSessionApi target = session == null ? parentSession : session;
        if (target == null) {
            return;
        }
        Map<String, Object> projection = describeOne(subagentId);
        if (projection == null) {
            return;
        }
        if (target == parentSession) {
            // The dispatcher owns the bound parent session stream: queueing keeps the update in
            // offer order with the activities and transcript messages of the same turn.
            dispatcher.offerStatus(projection);
            return;
        }
        SubagentStatusEvents.emitUpdated(target, projection);
    }

    // ---------------------------------------------------------------- persistence

    /**
     * Rebinds this control to the live parent session for the same session id.
     *
     * @param session new parent session, may be {@code null}
     */
    public void setParentSession(AgentSessionApi session) {
        if (session != parentSession) {
            stateLock.lock();
            try {
                mergedRecordsMarker = null;
            } finally {
                stateLock.unlock();
            }
        }
        parentSession = session;
        manager.setParentSession(session);
    }

    /**
     * Merges persisted subagent records from the parent session bucket into the closed view.
     *
     * <p>Idempotent: the bucket is only re-read when its revision changed.</p>
     */
    public void mergePersistedRecords() {
        AgentSessionApi session = parentSession;
        if (session == null) {
            return;
        }
        mergeBucketRecords(SubagentPersistence.readBucket(session));
    }

    /**
     * Loads persisted records, turns and activities from the parent session bucket once.
     */
    public void hydrate() {
        AgentSessionApi session = parentSession;
        if (session == null) {
            return;
        }
        stateLock.lock();
        try {
            if (hydrated) {
                return;
            }
        } finally {
            stateLock.unlock();
        }
        Map<String, Object> bucket = SubagentPersistence.readBucket(session);
        mergeBucketRecords(bucket);
        stateLock.lock();
        try {
            if (hydrated) {
                return;
            }
            ingestTurns(bucket);
            ingestActivities(bucket);
            hydrated = true;
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Persists closed records, live metadata, turns and activities into the parent session state.
     *
     * <p>Failures are swallowed with a warning, matching the Python implementation: a persistence
     * problem must never fail a turn.</p>
     */
    public void flush() {
        AgentSessionApi session = parentSession;
        if (session == null) {
            return;
        }
        try {
            stateLock.lock();
            try {
                Map<String, Object> bucket = SubagentPersistence.readBucket(session);
                Map<String, Object> records = sectionCopy(bucket.get("records"));
                Map<String, Object> persistedTurns = sectionCopy(bucket.get("turns"));
                Map<String, Object> persistedActivities = sectionCopy(bucket.get("activities"));

                for (Map.Entry<String, SubagentRecord> entry : closedRecords.entrySet()) {
                    records.put(entry.getKey(), entry.getValue().toMap());
                }
                for (SubagentMetadata metadata : registry.listLive()) {
                    records.put(metadata.getSubagentId(), metadataToRecord(metadata).toMap());
                }
                for (Map.Entry<String, List<SubagentTurn>> entry : turns.entrySet()) {
                    List<SubagentTurn> merged = mergeTurns(
                            turnsFromRaw(persistedTurns.get(entry.getKey())), entry.getValue());
                    persistedTurns.put(entry.getKey(), toMaps(merged));
                }
                for (Map.Entry<String, Deque<SubagentActivity>> entry : activities.entrySet()) {
                    List<SubagentActivity> merged = mergeActivities(
                            activitiesFromRaw(persistedActivities.get(entry.getKey())),
                            new ArrayList<>(entry.getValue()));
                    persistedActivities.put(entry.getKey(), toMaps(merged));
                }

                SubagentPersistence.Trimmed trimmed = SubagentPersistence.trimBucket(records,
                        persistedTurns, SubagentPersistence.maxPersistedRecords(config.maxSubagents()),
                        persistedActivities);
                int revision = intValue(bucket.get("revision")) + 1;
                Map<String, Object> partial = new LinkedHashMap<>();
                partial.put("records", trimmed.records());
                partial.put("turns", trimmed.turns());
                partial.put("activities", trimmed.activities());
                partial.put("revision", revision);
                SubagentPersistence.mergeBucket(session, partial);
            } finally {
                stateLock.unlock();
            }
        } catch (RuntimeException e) {
            LOGGER.warn("[SubagentControl] flush failed: {}", e.toString());
        }
    }

    /**
     * Writes the bucket to the parent session and checkpoints it.
     */
    public void persist() {
        flush();
        AgentSessionApi session = parentSession;
        if (session == null) {
            return;
        }
        try {
            session.commit();
        } catch (RuntimeException e) {
            LOGGER.warn("[SubagentControl] persist failed: {}", e.toString());
        }
    }

    /**
     * Returns a read-only parent-session view of subagents and their turn history.
     *
     * @param cursor continuation token of the previous page, {@code null} for the first page
     * @param pageSize page size, {@link SubagentPersistence#DEFAULT_SNAPSHOT_PAGE_SIZE} when {@code <= 0}
     * @return page of subagent statuses with merged turns/activities and the next cursor
     */
    public SubagentSnapshot snapshot(String cursor, int pageSize) {
        int effectivePageSize = pageSize <= 0 ? SubagentPersistence.DEFAULT_SNAPSHOT_PAGE_SIZE : pageSize;

        List<Map<String, Object>> subagents = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> row : describeLive()) {
            Object sid = row.get("subagent_id");
            if (sid != null && !String.valueOf(sid).isEmpty()) {
                seen.add(String.valueOf(sid));
            }
            subagents.add(row);
        }
        for (SubagentRecord record : closedSnapshot()) {
            if (seen.contains(record.subagentId())) {
                continue;
            }
            subagents.add(closedRecordToPayload(record));
        }

        List<SnapshotItem> merged = mergeSnapshotItems(allTurnsFlat(), allActivitiesFlat());
        int startIndex = cursorStartIndex(merged, cursor);
        int endIndex = Math.min(merged.size(), startIndex + effectivePageSize);
        List<SubagentTurn> pageTurns = new ArrayList<>();
        List<SubagentActivity> pageActivities = new ArrayList<>();
        String nextCursor = null;
        for (int index = startIndex; index < endIndex; index++) {
            SnapshotItem item = merged.get(index);
            if (item.turn != null) {
                pageTurns.add(item.turn);
            } else if (item.activity != null) {
                pageActivities.add(item.activity);
            }
        }
        if (endIndex < merged.size() && endIndex > startIndex) {
            SnapshotItem last = merged.get(endIndex - 1);
            nextCursor = last.subagentId + ":" + last.seq + ":" + last.kind;
        }
        return new SubagentSnapshot(subagents, pageTurns, pageActivities, nextCursor);
    }

    // ---------------------------------------------------------------- shutdown

    /**
     * Blocks until every live instance has no active turn, or the wait times out.
     *
     * <p>Test and diagnostic anchor: it never mutates state.</p>
     *
     * @param timeoutMillis maximum wait
     * @return {@code true} when all instances reported no active turn
     */
    public boolean awaitQuiescent(long timeoutMillis) {
        long deadlineNanos = System.nanoTime() + Math.max(0L, timeoutMillis) * 1_000_000L;
        while (true) {
            if (isQuiescent()) {
                return true;
            }
            long remainingMillis = remainingMillis(deadlineNanos);
            if (remainingMillis <= 0) {
                return isQuiescent();
            }
            stateLock.lock();
            try {
                statusChanged.awaitNanos(TimeUnit.MILLISECONDS.toNanos(
                        Math.min(remainingMillis, QUIESCE_POLL_MILLIS)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return isQuiescent();
            } finally {
                stateLock.unlock();
            }
        }
    }

    /**
     * Blocks until the event sink drained, or the wait times out.
     *
     * @param timeoutMillis maximum wait
     * @return {@code true} when every queued event reached the parent session stream
     */
    public boolean awaitEventsIdle(long timeoutMillis) {
        return dispatcher.awaitIdle(timeoutMillis);
    }

    /**
     * Closes every live subagent, persists the bucket and releases the pools.
     */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            cancelAll(REASON_PARENT_ENDED);
        } catch (RuntimeException e) {
            LOGGER.warn("[SubagentControl] close failed: {}", e.toString());
        } finally {
            // Drain the parent stream before the pools go, so the last status update of every
            // cancelled subagent still reaches it.
            dispatcher.close();
            shutdownPool(workerPool);
            shutdownPool(turnPool);
        }
    }

    private static void shutdownPool(ExecutorService pool) {
        if (pool == null) {
            return;
        }
        try {
            pool.shutdown();
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
        }
    }

    private boolean isQuiescent() {
        for (String sid : manager.listIds()) {
            SubagentInstance instance = manager.find(sid);
            if (instance != null && instance.hasActiveTurn()) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------- internals

    private void handleInstanceStatusChanged(String subagentId, SubagentStatus status) {
        stateLock.lock();
        try {
            statusChanged.signalAll();
        } finally {
            stateLock.unlock();
        }
        if (status.kind() == SubagentStatusKind.PENDING_INIT || status.kind() == SubagentStatusKind.RUNNING) {
            emitRunningForTurn(subagentId, null);
            return;
        }
        if (!SubagentStatusEvents.isTurnFinished(status)) {
            return;
        }
        SubagentMetadata metadata = registry.findMetadata(subagentId);
        SubagentInstance instance = manager.find(subagentId);
        if (metadata != null) {
            stateLock.lock();
            try {
                touchMetadataTimestamps(metadata, status);
                appendTurn(subagentId, metadata, instance, status);
            } finally {
                stateLock.unlock();
            }
        }
        emitStatusUpdate(subagentId, null);
        flush();
    }

    private void handleActivity(SubagentActivity activity) {
        if (activity == null) {
            return;
        }
        String taskId = activity.taskId() == null || activity.taskId().isBlank()
                ? resolveTaskId(activity.subagentId()) : activity.taskId();
        if (!taskId.isEmpty()) {
            GateKey key = new GateKey(activity.subagentId(), taskId);
            stateLock.lock();
            try {
                if (!activityReady.contains(key)) {
                    pendingActivities.computeIfAbsent(key, ignored -> new ArrayList<>()).add(activity);
                    return;
                }
            } finally {
                stateLock.unlock();
            }
        }
        dispatchActivity(activity);
    }

    private void dispatchActivity(SubagentActivity activity) {
        activityEmitter.emit(activity);
        if (!activity.isPersistable()) {
            return;
        }
        stateLock.lock();
        try {
            Deque<SubagentActivity> bucket = activities.computeIfAbsent(activity.subagentId(),
                    ignored -> new ArrayDeque<>(SubagentPersistence.MAX_ACTIVITIES_PER_INSTANCE));
            synchronized (bucket) {
                while (bucket.size() >= SubagentPersistence.MAX_ACTIVITIES_PER_INSTANCE) {
                    bucket.pollFirst();
                }
                bucket.addLast(activity);
            }
            activitySeq.merge(activity.subagentId(), activity.seq(), Math::max);
        } finally {
            stateLock.unlock();
        }
    }

    private void handleTranscriptMessage(SubagentMessage message) {
        if (message == null) {
            return;
        }
        transcriptEmitter.emit(message);
    }

    private void prepareTurnActivityGate(String subagentId, String taskId) {
        stateLock.lock();
        try {
            activityReady.removeIf(key -> key.subagentId.equals(subagentId));
            runningAnnounced.removeIf(key -> key.subagentId.equals(subagentId));
            pendingActivities.keySet().removeIf(key -> key.subagentId.equals(subagentId));
        } finally {
            stateLock.unlock();
        }
    }

    private void emitRunningForTurn(String subagentId, String taskId) {
        String resolvedTaskId = taskId == null || taskId.isBlank() ? resolveTaskId(subagentId) : taskId;
        if (resolvedTaskId.isEmpty()) {
            return;
        }
        GateKey key = new GateKey(subagentId, resolvedTaskId);
        stateLock.lock();
        try {
            if (activityReady.contains(key) || runningAnnounced.contains(key)) {
                return;
            }
            // Claimed before the emission so the spawn thread and the worker callback cannot both
            // announce the same turn as running (Python runs on one event loop).
            runningAnnounced.add(key);
        } finally {
            stateLock.unlock();
        }
        emitStatusUpdate(subagentId, null);
        Map<String, Object> projection = describeOne(subagentId);
        if (projection == null || !"running".equals(projection.get("status"))) {
            stateLock.lock();
            try {
                runningAnnounced.remove(key);
            } finally {
                stateLock.unlock();
            }
            return;
        }
        markActivityReady(key);
    }

    private void markActivityReady(GateKey key) {
        List<SubagentActivity> pending;
        stateLock.lock();
        try {
            activityReady.add(key);
            pending = pendingActivities.remove(key);
        } finally {
            stateLock.unlock();
        }
        if (pending == null) {
            return;
        }
        for (SubagentActivity activity : pending) {
            dispatchActivity(activity);
        }
    }

    private String resolveTaskId(String subagentId) {
        SubagentInstance instance = manager.find(subagentId);
        if (instance != null && instance.currentTaskId() != null && !instance.currentTaskId().isBlank()) {
            return instance.currentTaskId();
        }
        SubagentMetadata metadata = registry.findMetadata(subagentId);
        if (metadata != null && metadata.getCurrentTaskId() != null && !metadata.getCurrentTaskId().isBlank()) {
            return metadata.getCurrentTaskId();
        }
        return "";
    }

    private void appendTurn(String subagentId, SubagentMetadata metadata, SubagentInstance instance,
            SubagentStatus status) {
        String taskId = "";
        if (instance != null && instance.lastTaskId() != null && !instance.lastTaskId().isBlank()) {
            taskId = instance.lastTaskId();
        } else if (metadata.getCurrentTaskId() != null) {
            taskId = metadata.getCurrentTaskId();
        }

        List<SubagentTurn> existing = turns.getOrDefault(subagentId, List.of());
        if (!taskId.isEmpty()) {
            String effectiveTaskId = taskId;
            if (existing.stream().anyMatch(turn -> effectiveTaskId.equals(turn.taskId()))) {
                return;
            }
        }

        String answer = null;
        if (status.kind() == SubagentStatusKind.COMPLETED && instance != null) {
            answer = instance.lastOutput();
        }
        String outputFile = null;
        if (answer != null && !answer.isEmpty() && !taskId.isEmpty()) {
            try {
                outputFile = SubagentTurnOutputStore.writeTurnOutput(parentAgent, subagentId, taskId, answer);
            } catch (RuntimeException e) {
                LOGGER.warn("[SubagentControl] failed to write turn output: subagent_id={} task_id={} error={}",
                        subagentId, taskId, e.toString());
            }
        }

        int seq = turnSeq.getOrDefault(subagentId, 0) + 1;
        turnSeq.put(subagentId, seq);
        SubagentTurn turn = new SubagentTurn(subagentId, taskId, seq, metadata.getTaskDescription(), answer,
                SubagentStatusEvents.resolveTurnOutcome(status), System.currentTimeMillis(), outputFile);
        turns.computeIfAbsent(subagentId, ignored -> new ArrayList<>()).add(turn);
    }

    private SubagentTurn latestAnsweredTurn(String subagentId) {
        stateLock.lock();
        try {
            List<SubagentTurn> items = turns.get(subagentId);
            if (items == null) {
                return null;
            }
            for (int index = items.size() - 1; index >= 0; index--) {
                SubagentTurn turn = items.get(index);
                if (turn.answer() != null && !turn.answer().isEmpty()) {
                    return turn;
                }
            }
            return null;
        } finally {
            stateLock.unlock();
        }
    }

    private void touchMetadataTimestamps(SubagentMetadata metadata, SubagentStatus status) {
        long nowMs = System.currentTimeMillis();
        metadata.setUpdatedAtMs(nowMs);
        Map<String, Object> view = SubagentStatusEvents.mapStatusToView(status);
        if ("idle".equals(view.get("status"))) {
            metadata.setClosedAtMs(null);
        } else if (SubagentStatusEvents.isInstanceClosed(status) && metadata.getClosedAtMs() == null) {
            metadata.setClosedAtMs(nowMs);
        }
    }

    private SubagentStatus finalizeResumeIdle(String subagentId, SubagentInstance instance) {
        SubagentStatus status = instance.agentStatus();
        if (instance.hasActiveTurn()) {
            return status;
        }
        if (status.kind() != SubagentStatusKind.PENDING_INIT && status.kind() != SubagentStatusKind.RUNNING) {
            return status;
        }
        SubagentStatus idleStatus = SubagentStatus.completed(null);
        instance.publishStatus(idleStatus);
        SubagentMetadata metadata = registry.findMetadata(subagentId);
        if (metadata != null) {
            stateLock.lock();
            try {
                touchMetadataTimestamps(metadata, idleStatus);
            } finally {
                stateLock.unlock();
            }
        }
        emitStatusUpdate(subagentId, null);
        flush();
        return idleStatus;
    }

    private void evictFromMemory(String subagentId, String reason, boolean persist) {
        SubagentMetadata metadata = registry.findMetadata(subagentId);
        if (metadata != null && metadata.getClosedAtMs() == null) {
            metadata.setClosedAtMs(System.currentTimeMillis());
        }
        manager.remove(subagentId, reason);
        // The instance left the index, so its projectors go with it: a resumed instance starts
        // with a clean sequence and phase counter, exactly as in the Python manager.
        projectors.forget(subagentId);
        if (metadata != null) {
            storeClosedRecord(metadata, reason);
        }
        registry.release(subagentId);
        if (persist) {
            persist();
        } else {
            flush();
        }
    }

    private void storeClosedRecord(SubagentMetadata metadata, String closeReason) {
        long closedAtMs = metadata.getClosedAtMs() == null ? System.currentTimeMillis() : metadata.getClosedAtMs();
        SubagentRecord record = new SubagentRecord(metadata.getSubagentId(), metadata.getSubagentType(),
                metadata.getDisplayName(), metadata.getRole(), metadata.getTaskDescription(),
                (double) metadata.getCreatedAtMs(), (double) closedAtMs, (double) closedAtMs, closeReason);
        stateLock.lock();
        try {
            closedRecords.put(metadata.getSubagentId(), record);
            trimClosedRecords();
        } finally {
            stateLock.unlock();
        }
    }

    private void trimClosedRecords() {
        int limit = Math.max(config.maxSubagents() * 2, 1);
        if (closedRecords.size() <= limit) {
            return;
        }
        int excess = closedRecords.size() - limit;
        List<SubagentRecord> ordered = new ArrayList<>(closedRecords.values());
        ordered.sort(Comparator.comparingDouble(SubagentControl::recordClosedSortKey));
        for (int index = 0; index < excess; index++) {
            closedRecords.remove(ordered.get(index).subagentId());
        }
    }

    private static double recordClosedSortKey(SubagentRecord record) {
        return record.closedAtMs() != null ? record.closedAtMs() : record.updatedAtMs();
    }

    private SpawnReservation acquireSlot() {
        try {
            return registry.reserveSlot();
        } catch (BaseError error) {
            if (!config.enableLruEviction()) {
                throw error;
            }
            for (String sid : registry.lruCandidates()) {
                SubagentInstance instance = manager.find(sid);
                if (instance == null || !instance.isEvictable()) {
                    continue;
                }
                try {
                    close(sid, REASON_EVICTED);
                } catch (RuntimeException e) {
                    LOGGER.warn("[SubagentControl] eviction failed: subagent_id={} error={}", sid, e.toString());
                    continue;
                }
                return registry.reserveSlot();
            }
            throw error;
        }
    }

    private SubagentMetadata buildMetadataFromRecord(SubagentRecord record, String taskId) {
        long nowNanos = System.nanoTime();
        return new SubagentMetadata(record.subagentId(), record.subagentType(), record.displayName(),
                record.role(), parentSessionId, nowNanos, nowNanos, taskId, record.taskDescription(),
                (long) record.createdAtMs(), System.currentTimeMillis());
    }

    private SubagentRecord closedRecord(String subagentId) {
        stateLock.lock();
        try {
            return closedRecords.get(subagentId);
        } finally {
            stateLock.unlock();
        }
    }

    private void removeClosedRecord(String subagentId) {
        stateLock.lock();
        try {
            closedRecords.remove(subagentId);
        } finally {
            stateLock.unlock();
        }
    }

    private List<SubagentRecord> closedSnapshot() {
        stateLock.lock();
        try {
            return new ArrayList<>(closedRecords.values());
        } finally {
            stateLock.unlock();
        }
    }

    private SubagentPresentation resolveSpawnPresentation(String subagentType, String displayName, String role) {
        Object card = findSubagentCard(subagentType);
        return SubagentPresentation.resolve(displayName, role, subagentType, card);
    }

    private Object findSubagentCard(String subagentType) {
        if (subagentType == null || parentAgent == null) {
            return null;
        }
        List<SubagentTypeResolver.Candidate> candidates = SubagentTypeResolver.candidatesOf(parentAgent);
        SubagentTypeResolver.Candidate candidate = SubagentTypeResolver.findCandidate(candidates, subagentType);
        return candidate == null ? null : candidate.spec();
    }

    private static String truncateTaskDescription(String query) {
        String text = query == null ? "" : query.strip();
        if (text.length() <= TASK_DESCRIPTION_MAX_LEN) {
            return text;
        }
        return text.substring(0, TASK_DESCRIPTION_MAX_LEN);
    }

    private static List<String> dedupe(List<String> ids) {
        if (ids == null) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String id : ids) {
            if (id != null && !id.isBlank()) {
                unique.add(id);
            }
        }
        return new ArrayList<>(unique);
    }

    private static long remainingMillis(long deadlineNanos) {
        return (deadlineNanos - System.nanoTime()) / 1_000_000L;
    }

    // ---------------------------------------------------------------- persistence helpers

    private void mergeBucketRecords(Map<String, Object> bucket) {
        AgentSessionApi session = parentSession;
        if (session == null) {
            return;
        }
        String marker = System.identityHashCode(session) + ":" + intValue(bucket.get("revision"));
        stateLock.lock();
        try {
            if (marker.equals(mergedRecordsMarker)) {
                return;
            }
        } finally {
            stateLock.unlock();
        }
        Object rawRecords = bucket.get("records");
        if (!(rawRecords instanceof Map<?, ?> recordMap)) {
            return;
        }
        stateLock.lock();
        try {
            if (marker.equals(mergedRecordsMarker)) {
                return;
            }
            for (Map.Entry<?, ?> entry : recordMap.entrySet()) {
                String sid = String.valueOf(entry.getKey());
                if (manager.find(sid) != null) {
                    continue;
                }
                if (entry.getValue() instanceof Map<?, ?> raw) {
                    ingestPersistedRecord(sid, raw);
                }
            }
            mergedRecordsMarker = marker;
        } finally {
            stateLock.unlock();
        }
    }

    private void ingestPersistedRecord(String sid, Map<?, ?> raw) {
        SubagentRecord record = SubagentRecord.fromMap(toStringKeyedMap(raw));
        if (record.closedAtMs() == null) {
            double fallbackMs = record.updatedAtMs() != 0 ? record.updatedAtMs() : record.createdAtMs();
            record = new SubagentRecord(record.subagentId(), record.subagentType(), record.displayName(),
                    record.role(), record.taskDescription(), record.createdAtMs(),
                    record.updatedAtMs() == 0 ? fallbackMs : record.updatedAtMs(), fallbackMs,
                    REASON_PARENT_ENDED);
        }
        closedRecords.put(sid, record);
    }

    private void ingestTurns(Map<String, Object> bucket) {
        Object rawTurns = bucket.get("turns");
        if (!(rawTurns instanceof Map<?, ?> turnMap)) {
            return;
        }
        for (Map.Entry<?, ?> entry : turnMap.entrySet()) {
            String sid = String.valueOf(entry.getKey());
            List<SubagentTurn> items = turnsFromRaw(entry.getValue());
            if (items.isEmpty()) {
                continue;
            }
            items.sort(Comparator.comparingInt(SubagentTurn::seq));
            turns.put(sid, items);
            turnSeq.put(sid, items.stream().mapToInt(SubagentTurn::seq).max().orElse(0));
        }
    }

    private void ingestActivities(Map<String, Object> bucket) {
        Object rawActivities = bucket.get("activities");
        if (!(rawActivities instanceof Map<?, ?> activityMap)) {
            return;
        }
        for (Map.Entry<?, ?> entry : activityMap.entrySet()) {
            String sid = String.valueOf(entry.getKey());
            List<SubagentActivity> items = activitiesFromRaw(entry.getValue());
            if (items.isEmpty()) {
                continue;
            }
            items.sort(Comparator.comparingInt(SubagentActivity::seq));
            Deque<SubagentActivity> deque = new ArrayDeque<>(items);
            activities.put(sid, deque);
            activitySeq.put(sid, items.stream().mapToInt(SubagentActivity::seq).max().orElse(0));
        }
    }

    private static List<SubagentTurn> turnsFromRaw(Object raw) {
        List<SubagentTurn> items = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    items.add(SubagentTurn.fromMap(toStringKeyedMap(map)));
                }
            }
        }
        return items;
    }

    private static List<SubagentActivity> activitiesFromRaw(Object raw) {
        List<SubagentActivity> items = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    items.add(SubagentActivity.fromMap(toStringKeyedMap(map)));
                }
            }
        }
        return items;
    }

    private static List<SubagentTurn> mergeTurns(List<SubagentTurn> existing, List<SubagentTurn> pending) {
        Map<Integer, SubagentTurn> merged = new LinkedHashMap<>();
        for (SubagentTurn turn : existing) {
            merged.put(turn.seq(), turn);
        }
        for (SubagentTurn turn : pending) {
            merged.put(turn.seq(), turn);
        }
        List<Integer> keys = new ArrayList<>(merged.keySet());
        keys.sort(Integer::compareTo);
        List<SubagentTurn> ordered = new ArrayList<>(keys.size());
        for (Integer key : keys) {
            ordered.add(merged.get(key));
        }
        return ordered;
    }

    private static List<SubagentActivity> mergeActivities(List<SubagentActivity> existing,
            List<SubagentActivity> pending) {
        Map<Integer, SubagentActivity> merged = new LinkedHashMap<>();
        for (SubagentActivity activity : existing) {
            merged.put(activity.seq(), activity);
        }
        for (SubagentActivity activity : pending) {
            merged.put(activity.seq(), activity);
        }
        List<Integer> keys = new ArrayList<>(merged.keySet());
        keys.sort(Integer::compareTo);
        List<SubagentActivity> ordered = new ArrayList<>(keys.size());
        for (Integer key : keys) {
            ordered.add(merged.get(key));
        }
        return ordered;
    }

    private static List<Map<String, Object>> toMaps(List<?> items) {
        List<Map<String, Object>> maps = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item instanceof SubagentTurn turn) {
                maps.add(turn.toMap());
            } else if (item instanceof SubagentActivity activity) {
                maps.add(activity.toMap());
            }
        }
        return maps;
    }

    private static Map<String, Object> sectionCopy(Object raw) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return copy;
    }

    private static Map<String, Object> toStringKeyedMap(Map<?, ?> raw) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            map.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return map;
    }

    private static int intValue(Object raw) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.strip());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static SubagentRecord metadataToRecord(SubagentMetadata metadata) {
        Double closedAtMs = metadata.getClosedAtMs() == null ? null : (double) metadata.getClosedAtMs();
        return new SubagentRecord(metadata.getSubagentId(), metadata.getSubagentType(), metadata.getDisplayName(),
                metadata.getRole(), metadata.getTaskDescription(), (double) metadata.getCreatedAtMs(),
                (double) metadata.getUpdatedAtMs(), closedAtMs, null);
    }

    private Map<String, Object> closedRecordToPayload(SubagentRecord record) {
        String closeReason = record.closedReason() == null || record.closedReason().isBlank()
                ? REASON_PARENT_ENDED : record.closedReason();
        return SubagentStatusEvents.buildUpdatedPayload(record.subagentId(), record.subagentType(),
                record.displayName(), record.role(), parentSessionId, record.taskDescription(),
                record.createdAtMs(), record.updatedAtMs(), record.closedAtMs(),
                SubagentStatus.closed(closeReason), 0);
    }

    private Map<String, Object> metadataToPayload(SubagentMetadata metadata, SubagentStatus status,
            int revision) {
        Double closedAtMs = metadata.getClosedAtMs() == null ? null : (double) metadata.getClosedAtMs();
        return SubagentStatusEvents.buildUpdatedPayload(metadata.getSubagentId(), metadata.getSubagentType(),
                metadata.getDisplayName(), metadata.getRole(), parentSessionId, metadata.getTaskDescription(),
                (double) metadata.getCreatedAtMs(), (double) metadata.getUpdatedAtMs(), closedAtMs, status, revision);
    }

    // ---------------------------------------------------------------- snapshot helpers

    private List<SubagentTurn> allTurnsFlat() {
        stateLock.lock();
        try {
            List<SubagentTurn> flattened = new ArrayList<>();
            for (List<SubagentTurn> items : turns.values()) {
                flattened.addAll(items);
            }
            flattened.sort(Comparator.comparing(SubagentTurn::subagentId)
                    .thenComparingInt(SubagentTurn::seq));
            return flattened;
        } finally {
            stateLock.unlock();
        }
    }

    private List<SubagentActivity> allActivitiesFlat() {
        stateLock.lock();
        try {
            List<SubagentActivity> flattened = new ArrayList<>();
            for (Deque<SubagentActivity> items : activities.values()) {
                synchronized (items) {
                    flattened.addAll(items);
                }
            }
            flattened.sort(Comparator.comparing(SubagentActivity::subagentId)
                    .thenComparingInt(SubagentActivity::seq));
            return flattened;
        } finally {
            stateLock.unlock();
        }
    }

    private static List<SnapshotItem> mergeSnapshotItems(List<SubagentTurn> turns,
            List<SubagentActivity> activities) {
        List<SnapshotItem> items = new ArrayList<>(turns.size() + activities.size());
        for (SubagentTurn turn : turns) {
            items.add(new SnapshotItem("turn", turn.subagentId(), turn.seq(), turn.createdAtMs(), turn, null));
        }
        for (SubagentActivity activity : activities) {
            items.add(new SnapshotItem("activity", activity.subagentId(), activity.seq(), activity.atMs(),
                    null, activity));
        }
        items.sort(Comparator.comparing((SnapshotItem item) -> item.subagentId)
                .thenComparingInt(item -> item.seq)
                .thenComparing(item -> item.kind)
                .thenComparingDouble(item -> item.atMs));
        return items;
    }

    private static int cursorStartIndex(List<SnapshotItem> items, String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        String[] parts = cursor.split(":");
        if (parts.length < 2) {
            return 0;
        }
        String subagentId = parts[0];
        int seq;
        try {
            seq = Integer.parseInt(parts[1]);
        } catch (NumberFormatException ignored) {
            return 0;
        }
        String kind = parts.length > 2 ? parts[2] : null;
        for (int index = 0; index < items.size(); index++) {
            SnapshotItem item = items.get(index);
            if (!item.subagentId.equals(subagentId)) {
                continue;
            }
            if (item.seq > seq) {
                return index;
            }
            if (item.seq == seq && kind != null && item.kind.compareTo(kind) > 0) {
                return index;
            }
        }
        return items.size();
    }

    /**
     * Activity gate key: one turn of one instance.
     */
    private record GateKey(String subagentId, String taskId) {
    }

    /**
     * One merged snapshot entry: a turn or an activity.
     */
    private record SnapshotItem(String kind, String subagentId, int seq, double atMs, SubagentTurn turn,
            SubagentActivity activity) {
    }
}
