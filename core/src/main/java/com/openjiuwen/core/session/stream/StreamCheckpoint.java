/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.session.stream;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.logging.LoggingUtils;
import com.openjiuwen.core.common.utils.IsolatedActions;
import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.core.operator.OperatorStream;
import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.AgentTeamSession;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.harness.deep_agent.DeepAgentSession;

import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates checkpoint finalization for a producer-owned stream.
 * Result semantics stay with the producer. This class only defers producer
 * actions until commit succeeds and propagates the final failure.
 *
 * @since 2026-12-25
 */
public final class StreamCheckpoint {
    private static final StatusCode SAVE_FAILED = StatusCode.CHECKPOINTER_POST_AGENT_EXECUTION_ERROR;

    private final AgentSessionApi session;
    private final StreamEmitter emitter;
    private final TenantContext runTenant;
    private final AtomicBoolean finished = new AtomicBoolean();

    private StreamCheckpoint(AgentSessionApi session, BaseSession inner) {
        this.session = session;
        this.emitter = inner.streamWriterManager().streamEmitter();
        this.runTenant = TenantContextHolder.getCurrentTenant();
        emitter.beginCheckpoint();
    }

    /**
     * Start producer-owned checkpoint finalization only for a session with an
     * active checkpointer.
     *
     * @param session agent session
     * @return coordinator, or an empty Optional when checkpointing is unavailable
     */
    public static Optional<StreamCheckpoint> begin(AgentSessionApi session) {
        return streamSession(session)
                .filter(inner -> session.isCheckpointEnabled())
                .map(inner -> new StreamCheckpoint(session, inner));
    }

    /**
     * Return the backing session for built-in agent stream producers.
     *
     * @param session agent session
     * @return backing session, or an empty Optional when unavailable
     */
    public static Optional<BaseSession> streamSession(AgentSessionApi session) {
        if (session instanceof AgentSession agent) {
            return Optional.ofNullable(agent.getInner());
        }
        if (session instanceof AgentGroupSession group) {
            return Optional.ofNullable(group.getInner());
        }
        if (session instanceof AgentTeamSession team) {
            return Optional.ofNullable(team.getInner());
        }
        return session instanceof DeepAgentSession deep ? Optional.ofNullable(deep.getInner()) : Optional.empty();
    }

    /**
     * Check whether the error indicates a checkpoint save failure.
     *
     * @param failure error to inspect
     * @return true if the error has the checkpoint save failure status
     */
    public static boolean isSaveFailure(Throwable failure) {
        return failure instanceof BaseError error && error.getStatus() == SAVE_FAILED;
    }

    /**
     * Get the failure recorded for this stream.
     *
     * @param session session to inspect
     * @return recorded failure, or {@code null} if the session or failure is absent
     */
    public static RuntimeException failureOf(AgentSessionApi session) {
        return Optional.ofNullable(session).map(AgentSessionApi::checkpointFailure).orElse(null);
    }

    /**
     * Record the stream failure when a session is available.
     *
     * @param session session receiving the failure
     * @param failure failure to propagate
     */
    public static void recordFailure(AgentSessionApi session, RuntimeException failure) {
        if (session != null) {
            session.recordCheckpointFailure(failure);
        }
    }

    /**
     * Commit state and let the last producer release pending output and close the stream.
     *
     * @param copyRunState action that copies the run state before output is released
     */
    public void finish(Runnable copyRunState) {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        try (StreamCleanup cleanup = new StreamCleanup()) {
            if (session.checkpointFailure() == null) {
                TenantContext previousTenant = TenantContextHolder.getCurrentTenant();
                try {
                    TenantContextHolder.setCurrentTenant(runTenant);
                    runStreamAction(() -> {
                        if (!session.isPostRunDone()) {
                            session.commit();
                            session.markPostRunDone();
                        }
                    }).ifPresent(failure -> {
                        session.recordCheckpointFailure(saveFailure(failure));
                        Loggers.SESSION.warning("Agent checkpoint save failed, sessionId={}, errorType={}",
                                session.getSessionId(), failure.getClass().getSimpleName());
                    });
                } finally {
                    TenantContextHolder.setCurrentTenant(previousTenant);
                }
            }
            if (session.checkpointFailure() != null) {
                session.markPostRunDone();
            }
            runStreamAction(copyRunState).ifPresent(session::recordCheckpointFailure);
            cleanup.shouldCloseStream = emitter.completeCheckpoint();
        }
    }

    static Optional<RuntimeException> runStreamAction(Runnable action) {
        return IsolatedActions.runIsolated(action).map(failure -> {
            if (failure instanceof Error fatal) {
                throw fatal;
            }
            return failure instanceof RuntimeException runtime ? runtime : new IllegalStateException(failure);
        });
    }

    private final class StreamCleanup implements AutoCloseable {
        private boolean shouldCloseStream = true;

        @Override
        public void close() {
            LoggingUtils.setSessionId();
            if (!shouldCloseStream) {
                return;
            }
            if (session.checkpointFailure() == null) {
                session.closeStream();
            } else {
                runStreamAction(session::closeStream).ifPresent(session::recordCheckpointFailure);
            }
        }
    }

    /**
     * Give a failed checkpoint a stable error code while retaining the cause.
     *
     * @param cause original save failure
     * @return error with the checkpoint save failure status
     */
    public static BaseError saveFailure(Throwable cause) {
        if (cause instanceof BaseError failure && isSaveFailure(failure)) {
            return failure;
        }
        return ErrorHelper.buildError(SAVE_FAILED, "Execution state could not be saved", null, cause, Map.of());
    }

    /**
     * Mark streams whose producer owns checkpointing, including early close.
     *
     * @param iterator stream to wrap
     * @return iterator marked as producer-owned
     */
    public static Iterator<Object> ownedByProducer(Iterator<Object> iterator) {
        return new ProducerOwnedIterator(iterator);
    }

    /**
     * Check whether the stream producer handles checkpointing.
     *
     * @param iterator stream to inspect
     * @return true if the producer owns checkpointing
     */
    public static boolean isOwnedByProducer(Iterator<Object> iterator) {
        return iterator instanceof ProducerOwnedIterator;
    }

    private record ProducerOwnedIterator(Iterator<Object> delegate) implements OperatorStream<Object> {
        @Override
        public boolean hasNext() {
            return delegate.hasNext();
        }

        @Override
        public Object next() {
            return delegate.next();
        }

        @Override
        public void close() {
            if (delegate instanceof OperatorStream<?> stream) {
                stream.close();
            }
        }
    }
}
