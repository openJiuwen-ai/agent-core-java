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
import com.openjiuwen.core.session.AgentSessionApi;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates checkpoint finalization for a producer-owned stream.
 * Result semantics stay with the producer. This class only defers producer
 * actions until commit succeeds and propagates the final failure.
 */
public final class StreamCheckpoint {
    private static final StatusCode SAVE_FAILED = StatusCode.CHECKPOINTER_POST_AGENT_EXECUTION_ERROR;

    private final AgentSessionApi.Streaming session;
    private final StreamEmitter emitter;
    private final TenantContext runTenant;
    private final AtomicBoolean finished = new AtomicBoolean();

    private StreamCheckpoint(AgentSessionApi.Streaming session) {
        this.session = session;
        this.emitter = session.getInner().streamWriterManager().streamEmitter();
        this.runTenant = TenantContextHolder.getCurrentTenant();
        emitter.beginCheckpoint();
    }

    /**
     * Start producer-owned checkpoint finalization only for a session with an
     * active checkpointer.
     *
     * @param session agent session
     * @return coordinator, or null when checkpointing is disabled
     */
    public static StreamCheckpoint begin(AgentSessionApi session) {
        if (session instanceof AgentSessionApi.Streaming streaming && session.isCheckpointEnabled()) {
            return new StreamCheckpoint(streaming);
        }
        return null;
    }

    public static boolean isSaveFailure(Throwable failure) {
        return failure instanceof BaseError error && error.getStatus() == SAVE_FAILED;
    }

    public static RuntimeException failureOf(AgentSessionApi session) {
        return session == null ? null : session.checkpointFailure();
    }

    public static void recordFailure(AgentSessionApi session, RuntimeException failure) {
        if (session != null) {
            session.recordCheckpointFailure(failure);
        }
    }

    /** Commit state, release producer actions, then close the stream. */
    public void finish(Runnable copyRunState) {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        try (StreamCleanup cleanup = new StreamCleanup()) {
            if (session.checkpointFailure() == null) {
                TenantContext previousTenant = TenantContextHolder.getCurrentTenant();
                try {
                    TenantContextHolder.setCurrentTenant(runTenant);
                    runStreamAction(session::commitPostRun).ifPresent(failure -> {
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
            cleanup.closeStream = emitter.completeCheckpoint();
        }
    }

    static java.util.Optional<RuntimeException> runStreamAction(Runnable action) {
        return IsolatedActions.runIsolated(action).map(failure -> {
            if (failure instanceof Error fatal) {
                throw fatal;
            }
            return failure instanceof RuntimeException runtime ? runtime : new IllegalStateException(failure);
        });
    }

    private final class StreamCleanup implements AutoCloseable {
        private boolean closeStream = true;

        @Override
        public void close() {
            LoggingUtils.setSessionId();
            if (!closeStream) {
                return;
            }
            if (session.checkpointFailure() == null) {
                session.closeStream();
            } else {
                runStreamAction(session::closeStream).ifPresent(session::recordCheckpointFailure);
            }
        }
    }

    /** Give a failed checkpoint a stable error code while retaining the cause. */
    public static BaseError saveFailure(Throwable cause) {
        if (cause instanceof BaseError failure && isSaveFailure(failure)) {
            return failure;
        }
        return ErrorHelper.buildError(SAVE_FAILED, "Execution state could not be saved", null, cause, Map.of());
    }

    /** Mark streams whose producer owns checkpointing, including early close. */
    public static Iterator<Object> ownedByProducer(Iterator<Object> iterator) {
        return new ProducerOwnedIterator(iterator);
    }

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
