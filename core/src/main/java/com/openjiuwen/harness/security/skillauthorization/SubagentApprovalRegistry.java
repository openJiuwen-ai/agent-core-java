/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.security.skillauthorization;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * Routes a delegated approval of a child agent to the user of the owning session and back.
 *
 * <p>A request is one-shot: it waits until it is answered, times out or is cancelled. Each session serves one card
 * at a time, so a second request of the same session waits until the first one is settled, and a scope cannot hold
 * two requests at once. A session holds at most {@code maxPendingPerSession} requests.</p>
 *
 * <p>Deviations from the Python registry, which is built on asyncio: the sender runs on the calling thread, so a
 * cancellation that arrives while the sender is still running takes effect as soon as the sender returns; and the
 * terminal notification is not bounded by a timeout.</p>
 *
 * <p>Mirrors {@code SubagentApprovalRegistry} in
 * {@code openjiuwen/harness/security/skill_authorization/subagent_approval_registry.py}.</p>
 *
 * @since 2026-12-26
 */
public final class SubagentApprovalRegistry {
    private static final Logger LOGGER = LoggerFactory.getLogger(SubagentApprovalRegistry.class);

    private static final int DEFAULT_MAX_PENDING_PER_SESSION = 5;
    private static volatile SubagentApprovalRegistry instance;

    private final ReentrantLock guard = new ReentrantLock();
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private final Map<String, ReentrantLock> sessionLocks = new LinkedHashMap<>();
    private final int maxPendingPerSession;

    /**
     * Creates a registry that holds five pending requests per session.
     */
    private SubagentApprovalRegistry() {
        this(DEFAULT_MAX_PENDING_PER_SESSION);
    }

    /**
     * Creates a registry.
     *
     * @param maxPendingPerSession pending requests one session may hold at once
     * @throws IllegalArgumentException when the limit is not positive
     */
    private SubagentApprovalRegistry(int maxPendingPerSession) {
        if (maxPendingPerSession <= 0) {
            throw new IllegalArgumentException("max_pending_per_session 必须大于 0");
        }
        this.maxPendingPerSession = maxPendingPerSession;
    }

    /**
     * Shows the request to the user.
     */
    @FunctionalInterface
    public interface ApprovalSender {
        /**
         * Shows the request.
         *
         * @param request the request to show
         */
        void send(SubagentApprovalRequest request);
    }

    /**
     * Tells the user interface to remove a request that ended without an answer.
     */
    @FunctionalInterface
    public interface ApprovalExpirySender {
        /**
         * Notifies the terminal state of the request.
         *
         * @param request the request that ended
         * @param reason {@code timeout} or {@code cancelled}
         */
        void send(SubagentApprovalRequest request, String reason);
    }

    /**
     * Parameter bundle of one delegated approval request.
     *
     * @param kind what is being approved
     * @param sessionId session that owns the request
     * @param agentScopeId agent scope that asks
     * @param toolCallId tool call the request belongs to
     * @param payload card shown to the user
     * @param sender shows the request; it runs before the response time-to-live starts
     * @param expirySender receives the terminal state when the request times out or is cancelled, or {@code null}
     * @param timeout how long the answer may take, counted after the request was shown
     */
    public record ApprovalSpec(SubagentApprovalKind kind, String sessionId, String agentScopeId, String toolCallId,
            Map<String, Object> payload, ApprovalSender sender, ApprovalExpirySender expirySender, Duration timeout) {
    }

    private record Pending(SubagentApprovalRequest request, CompletableFuture<Object> future) {
    }

    /**
     * Creates an isolated registry, for tests and for a host that manages its own instances.
     *
     * @param maxPendingPerSession pending requests one session may hold at once
     * @return a new registry
     * @throws IllegalArgumentException when the limit is not positive
     */
    public static SubagentApprovalRegistry create(int maxPendingPerSession) {
        return new SubagentApprovalRegistry(maxPendingPerSession);
    }

    /**
     * Returns the process-wide registry, created on first use.
     *
     * @return the process-wide registry, created on first use
     */
    public static SubagentApprovalRegistry getInstance() {
        SubagentApprovalRegistry current = instance;
        if (current == null) {
            synchronized (SubagentApprovalRegistry.class) {
                current = instance;
                if (current == null) {
                    current = new SubagentApprovalRegistry();
                    instance = current;
                }
            }
        }
        return current;
    }

    /**
     * Returns the process-wide registry when one was already created.
     *
     * @return the process-wide registry, or an empty optional when none was created yet
     */
    public static Optional<SubagentApprovalRegistry> peekInstance() {
        SubagentApprovalRegistry current = instance;
        if (current == null) {
            synchronized (SubagentApprovalRegistry.class) {
                current = instance;
                if (current == null) {
                    return Optional.empty();
                }
            }
        }
        return Optional.of(current);
    }

    /**
     * Replaces the process-wide registry; a new one is created on next use. For tests.
     */
    public static void resetInstanceForTests() {
        SubagentApprovalRegistry previous = instance;
        instance = null;
        if (previous != null) {
            previous.clearAll();
        }
    }

    /**
     * Returns number of requests waiting for an answer.
     *
     * @return number of requests waiting for an answer
     */
    public int pendingCount() {
        guard.lock();
        try {
            return pending.size();
        } finally {
            guard.unlock();
        }
    }

    /**
     * Returns copies of the requests waiting for an answer.
     *
     * @return copies of the requests waiting for an answer
     */
    public List<SubagentApprovalRequest> pendingRequests() {
        guard.lock();
        try {
            List<SubagentApprovalRequest> requests = new ArrayList<>();
            pending.values().forEach(item -> requests.add(item.request().copy()));
            return requests;
        } finally {
            guard.unlock();
        }
    }

    /**
     * Raises one request and waits for its answer.
     *
     * @param spec request parameters and callbacks
     * @return the answer
     * @throws IllegalArgumentException when a key part is blank or the timeout is not positive
     * @throws SubagentApprovalCapacityException when the scope or the session already holds too many requests
     * @throws SubagentApprovalTimeoutException when no answer arrived in time
     * @throws SubagentApprovalCancelledException when lifecycle management withdrew the request
     * @throws InterruptedException when the waiting thread was interrupted
     */
    public Object request(ApprovalSpec spec) throws InterruptedException {
        String sid = spec.sessionId() == null ? "" : spec.sessionId().strip();
        String scope = spec.agentScopeId() == null ? "" : spec.agentScopeId().strip();
        String callId = spec.toolCallId() == null ? "" : spec.toolCallId().strip();
        if (sid.isEmpty() || scope.isEmpty() || callId.isEmpty()) {
            throw new IllegalArgumentException("session_id、agent_scope_id、tool_call_id 均不能为空");
        }
        long timeoutNanos = spec.timeout() == null ? 0L : spec.timeout().toNanos();
        if (timeoutNanos <= 0L) {
            throw new IllegalArgumentException("timeout 必须大于 0");
        }
        SubagentApprovalRequest request = new SubagentApprovalRequest(
                "subagent_" + spec.kind().value() + "_" + UUID.randomUUID().toString().replace("-", ""), spec.kind(),
                sid, scope, callId, spec.payload(), System.currentTimeMillis());
        CompletableFuture<Object> future = new CompletableFuture<>();
        ReentrantLock sessionLock = registerPending(request, future);
        try {
            sessionLock.lockInterruptibly();
            try {
                return awaitOutcome(spec, request, future, timeoutNanos);
            } finally {
                sessionLock.unlock();
            }
        } finally {
            releasePending(request.approvalId(), sid, future, sessionLock);
        }
    }

    private ReentrantLock registerPending(SubagentApprovalRequest request, CompletableFuture<Object> future) {
        guard.lock();
        try {
            boolean isScopeBusy = pending.values().stream().anyMatch(item ->
                    item.request().sessionId().equals(request.sessionId())
                            && item.request().agentScopeId().equals(request.agentScopeId()));
            if (isScopeBusy) {
                throw new SubagentApprovalCapacityException("scope already has a pending approval: session="
                        + SkillJson.pythonRepr(request.sessionId()) + " scope="
                        + SkillJson.pythonRepr(request.agentScopeId()));
            }
            long sessionCount = pending.values().stream()
                    .filter(item -> item.request().sessionId().equals(request.sessionId())).count();
            if (sessionCount >= maxPendingPerSession) {
                throw new SubagentApprovalCapacityException("session pending approval limit reached: session="
                        + SkillJson.pythonRepr(request.sessionId()) + " limit=" + maxPendingPerSession);
            }
            pending.put(request.approvalId(), new Pending(request, future));
            return sessionLocks.computeIfAbsent(request.sessionId(), ignored -> new ReentrantLock());
        } finally {
            guard.unlock();
        }
    }

    private Object awaitOutcome(ApprovalSpec spec, SubagentApprovalRequest request,
            CompletableFuture<Object> future, long timeoutNanos) throws InterruptedException {
        if (future.isDone()) {
            // Lifecycle management settled the request while this one waited for its turn.
            return outcome(future);
        }
        spec.sender().send(request);
        if (future.isDone()) {
            // Lifecycle management settled the request while it was being shown.
            if (cancelled(future)) {
                notifyExpiry(spec.expirySender(), request, "cancelled");
            }
            return outcome(future);
        }
        try {
            return future.get(timeoutNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException timeoutError) {
            // A late click is void before the front end is told to drop the card.
            discardPending(request.approvalId(), future);
            notifyExpiry(spec.expirySender(), request, "timeout");
            throw new SubagentApprovalTimeoutException("delegated approval response timed out");
        } catch (ExecutionException executionError) {
            if (executionError.getCause() instanceof SubagentApprovalCancelledException) {
                notifyExpiry(spec.expirySender(), request, "cancelled");
            }
            throw asRuntimeException(executionError.getCause());
        } catch (InterruptedException interrupted) {
            discardPending(request.approvalId(), future);
            notifyExpiry(spec.expirySender(), request, "cancelled");
            throw interrupted;
        }
    }

    private void releasePending(String approvalId, String sessionId, CompletableFuture<Object> future,
            ReentrantLock sessionLock) {
        guard.lock();
        try {
            Pending current = pending.get(approvalId);
            if (current != null && current.future() == future) {
                pending.remove(approvalId);
            }
            // The session lock is released once the session holds no request and nobody waits for the lock.
            boolean isSessionIdle = pending.values().stream()
                    .noneMatch(item -> item.request().sessionId().equals(sessionId));
            if (isSessionIdle && !sessionLock.hasQueuedThreads()) {
                sessionLocks.remove(sessionId);
            }
        } finally {
            guard.unlock();
        }
        future.cancel(false);
    }

    /**
     * Delivers the answer to one pending request. The approval id is the key; the agent scope is an optional
     * cross-check, because a client that resumes a chat often omits it.
     *
     * @param sessionId session that owns the request
     * @param approvalId id of the request
     * @param kind kind the answer belongs to
     * @param answer the answer
     * @param agentScopeId scope the answer is meant for, or {@code null} to skip the cross-check
     * @return {@code true} when a matching request was answered
     */
    public boolean resolve(String sessionId, String approvalId, SubagentApprovalKind kind, Object answer,
            String agentScopeId) {
        String sid = sessionId == null ? "" : sessionId.strip();
        String requestId = approvalId == null ? "" : approvalId.strip();
        String scope = agentScopeId == null ? "" : agentScopeId.strip();
        if (sid.isEmpty() || requestId.isEmpty()) {
            return false;
        }
        Pending item;
        guard.lock();
        try {
            item = pending.get(requestId);
            if (item == null) {
                return false;
            }
            SubagentApprovalRequest request = item.request();
            if (!request.sessionId().equals(sid) || request.kind() != kind) {
                return false;
            }
            if (!scope.isEmpty() && !request.agentScopeId().equals(scope)) {
                LOGGER.warn("[skill_authorization] subagent.approval_scope_mismatch session={} expected_scope={} "
                        + "got_scope={} kind={}", sid, request.agentScopeId(), scope, kind.value());
                return false;
            }
            pending.remove(requestId);
        } finally {
            guard.unlock();
        }
        item.future().complete(answer);
        LOGGER.info("[skill_authorization] subagent.approval_resolved kind={} session={} scope={}", kind.value(), sid,
                item.request().agentScopeId());
        return true;
    }

    /**
     * Withdraws every request of one agent scope.
     *
     * @param sessionId session that owns the requests
     * @param agentScopeId agent scope that asked
     * @return number of requests withdrawn
     */
    public int cancelScope(String sessionId, String agentScopeId) {
        String sid = sessionId == null ? "" : sessionId.strip();
        String scope = agentScopeId == null ? "" : agentScopeId.strip();
        return cancelMatching(item -> item.request().sessionId().equals(sid)
                && item.request().agentScopeId().equals(scope));
    }

    /**
     * Withdraws every request of one session.
     *
     * @param sessionId session that owns the requests
     * @return number of requests withdrawn
     */
    public int cancelSession(String sessionId) {
        String sid = sessionId == null ? "" : sessionId.strip();
        return cancelMatching(item -> item.request().sessionId().equals(sid));
    }

    /**
     * Returns number of requests withdrawn.
     *
     * @return number of requests withdrawn
     */
    public int clearAll() {
        return cancelMatching(item -> true);
    }

    private int cancelMatching(Predicate<Pending> matches) {
        List<Pending> withdrawn = new ArrayList<>();
        guard.lock();
        try {
            for (String approvalId : new ArrayList<>(pending.keySet())) {
                Pending item = pending.get(approvalId);
                if (item != null && matches.test(item)) {
                    pending.remove(approvalId);
                    withdrawn.add(item);
                }
            }
            // A session lock is not removed here: a withdrawn request may still hold it and has to send its
            // terminal event first. The request itself releases the lock when it returns.
        } finally {
            guard.unlock();
        }
        for (Pending item : withdrawn) {
            item.future().completeExceptionally(new SubagentApprovalCancelledException());
        }
        return withdrawn.size();
    }

    private void discardPending(String approvalId, CompletableFuture<Object> future) {
        guard.lock();
        try {
            Pending current = pending.get(approvalId);
            if (current != null && current.future() == future) {
                pending.remove(approvalId);
            }
        } finally {
            guard.unlock();
        }
    }

    private static void notifyExpiry(ApprovalExpirySender expirySender, SubagentApprovalRequest request,
            String reason) {
        if (expirySender == null) {
            return;
        }
        try {
            expirySender.send(request, reason);
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException error) {
            // A failed terminal notification must not cover the original timeout or cancellation.
            LOGGER.warn("[skill_authorization] subagent.approval_expiry_notify_failed kind={} session={} scope={} "
                    + "reason={}", request.kind().value(), request.sessionId(), request.agentScopeId(), reason, error);
        }
    }

    private static Object outcome(CompletableFuture<Object> future) throws InterruptedException {
        try {
            return future.get();
        } catch (ExecutionException executionError) {
            throw asRuntimeException(executionError.getCause());
        }
    }

    private static boolean cancelled(CompletableFuture<Object> future) {
        if (!future.isCompletedExceptionally()) {
            return false;
        }
        try {
            future.getNow(null);
            return false;
        } catch (java.util.concurrent.CompletionException error) {
            return error.getCause() instanceof SubagentApprovalCancelledException;
        }
    }

    private static RuntimeException asRuntimeException(Throwable cause) {
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(cause);
    }
}
