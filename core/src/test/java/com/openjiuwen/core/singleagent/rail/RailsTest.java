/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.rail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Focused tests for rail decorator support.
 *
 * <p>Mirrors Python's {@code rail} decorator in
 * {@code openjiuwen/core/single_agent/rail/base.py}.</p>
 */
class RailsTest {

    @Test
    void forceFinishFromBeforeReturnsRequestedResultAndSkipsBody() {
        RecordingContext context = new RecordingContext();
        context.onBefore = () -> context.requestForceFinish(Map.of("output", "blocked", "result_type", "answer"));
        AtomicInteger calls = new AtomicInteger();

        Object result = Rails.run(
                context,
                AgentCallbackEvent.BEFORE_MODEL_CALL,
                AgentCallbackEvent.AFTER_MODEL_CALL,
                AgentCallbackEvent.ON_MODEL_EXCEPTION,
                () -> {
                    calls.incrementAndGet();
                    return Map.of("output", "body");
                }
        );

        assertThat(result).isEqualTo(Map.of("output", "blocked", "result_type", "answer"));
        assertThat(calls).hasValue(0);
        assertThat(context.events).containsExactly(
                AgentCallbackEvent.BEFORE_MODEL_CALL,
                AgentCallbackEvent.AFTER_MODEL_CALL
        );
    }

    @Test
    void observingPendingForceFinishDoesNotConsumeRequestOrSignal() {
        AgentCallbackContext context = new AgentCallbackContext();
        Map<String, Object> result = Map.of("output", "verified", "result_type", "answer");
        context.requestForceFinish(result);

        ForceFinishRequest observed = context.getForceFinishRequest();
        assertThat(observed.getResult()).isEqualTo(result);
        assertThat(context.getForceFinishRequest()).isSameAs(observed);
        assertThat(context.hasForceFinishRequest()).isTrue();
        assertThat(context.consumeForceFinishSignal()).isFalse();
        assertThat(context.consumeForceFinish()).isSameAs(observed);
        assertThat(context.getForceFinishRequest()).isNull();
        assertThat(context.hasForceFinishRequest()).isFalse();
        assertThat(context.consumeForceFinishSignal()).isTrue();
    }

    @Test
    void cancellationSkipsAfterAndExceptionCallbacks() {
        RecordingContext context = new RecordingContext();

        assertThatThrownBy(() -> Rails.run(
                context,
                AgentCallbackEvent.BEFORE_TOOL_CALL,
                AgentCallbackEvent.AFTER_TOOL_CALL,
                AgentCallbackEvent.ON_TOOL_EXCEPTION,
                () -> {
                    throw new CancellationException("cancelled");
                }
        )).isInstanceOf(CancellationException.class);

        assertThat(context.events).containsExactly(AgentCallbackEvent.BEFORE_TOOL_CALL);
    }

    @Test
    void exceptionHookCanRequestRetry() {
        RecordingContext context = new RecordingContext();
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Integer> retryAttemptAtException = new AtomicReference<>();
        context.onException = () -> {
            retryAttemptAtException.set(context.getRetryAttempt());
            context.requestRetry(0.0D);
        };

        Object result = Rails.run(
                context,
                AgentCallbackEvent.BEFORE_MODEL_CALL,
                AgentCallbackEvent.AFTER_MODEL_CALL,
                AgentCallbackEvent.ON_MODEL_EXCEPTION,
                () -> {
                    if (calls.getAndIncrement() == 0) {
                        throw new IllegalStateException("transient");
                    }
                    return "ok";
                }
        );

        assertThat(result).isEqualTo("ok");
        assertThat(calls).hasValue(2);
        assertThat(retryAttemptAtException).hasValue(0);
        assertThat(context.getRetryAttempt()).isEqualTo(1);
        assertThat(context.events).containsExactly(
                AgentCallbackEvent.BEFORE_MODEL_CALL,
                AgentCallbackEvent.ON_MODEL_EXCEPTION,
                AgentCallbackEvent.AFTER_MODEL_CALL,
                AgentCallbackEvent.BEFORE_MODEL_CALL,
                AgentCallbackEvent.AFTER_MODEL_CALL
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retryPreparationFailureReachesExceptionCallbackAfterBeforeCallback(boolean asyncPreparation) {
        RecordingContext context = new RecordingContext();
        AtomicReference<Exception> retryException = new AtomicReference<>();
        context.onException = () -> {
            if (context.getRetryAttempt() == 0) {
                context.requestRetry(0);
            } else {
                retryException.set(context.getException());
            }
        };
        IllegalStateException preparationFailure = new IllegalStateException("retry preparation failed");
        RuntimeException failure = asyncPreparation ? new CompletionException(preparationFailure) : preparationFailure;

        assertThatThrownBy(() -> runModelOperation(context, new Rails.RailedOperation() {
            @Override
            public void beforeAttempt() {
                if (context.getRetryAttempt() == 1) {
                    throw failure;
                }
            }

            @Override
            public Object execute() {
                throw new IllegalStateException("model failed");
            }
        })).isSameAs(failure);

        assertThat(context.getRetryAttempt()).isEqualTo(1);
        assertThat(retryException).hasValue(failure);
        assertThat(context.events).containsExactly(AgentCallbackEvent.BEFORE_MODEL_CALL,
                AgentCallbackEvent.ON_MODEL_EXCEPTION, AgentCallbackEvent.AFTER_MODEL_CALL,
                AgentCallbackEvent.BEFORE_MODEL_CALL, AgentCallbackEvent.ON_MODEL_EXCEPTION,
                AgentCallbackEvent.AFTER_MODEL_CALL);
    }

    @Test
    void retryPreparationFailurePreservesForceFinishFromBeforeCallback() {
        RecordingContext context = new RecordingContext();
        Map<String, Object> finished = Map.of("output", "budget expired");
        context.onBefore = () -> {
            if (context.getRetryAttempt() == 1) {
                context.requestForceFinish(finished);
            }
        };
        context.onException = () -> {
            if (context.getRetryAttempt() == 0) {
                context.requestRetry(0);
            }
        };
        AtomicInteger preparations = new AtomicInteger();

        Object result = runModelOperation(context, new Rails.RailedOperation() {
            @Override
            public void beforeAttempt() {
                preparations.incrementAndGet();
                if (context.getRetryAttempt() == 1) {
                    throw new IllegalStateException("retry preparation failed");
                }
            }

            @Override
            public Object execute() {
                assertThat(context.getRetryAttempt()).isZero();
                throw new IllegalStateException("model failed");
            }
        });

        assertThat(result).isEqualTo(finished);
        assertThat(preparations).hasValue(2);
        assertThat(context.events).containsExactly(AgentCallbackEvent.BEFORE_MODEL_CALL,
                AgentCallbackEvent.ON_MODEL_EXCEPTION, AgentCallbackEvent.AFTER_MODEL_CALL,
                AgentCallbackEvent.BEFORE_MODEL_CALL, AgentCallbackEvent.AFTER_MODEL_CALL);
    }

    @ParameterizedTest
    @CsvSource({"BEFORE_MODEL_CALL,ON_MODEL_EXCEPTION,AFTER_MODEL_CALL",
            "BEFORE_TOOL_CALL,ON_TOOL_EXCEPTION,AFTER_TOOL_CALL"})
    void forceFinishFromAfterCallbackSkipsNextAttempt(AgentCallbackEvent before, AgentCallbackEvent onException,
            AgentCallbackEvent after) {
        RecordingContext context = new RecordingContext();
        Map<String, Object> finished = Map.of("output", "budget expired");
        context.onException = () -> context.requestRetry(0);
        context.onAfter = () -> context.requestForceFinish(finished);
        AtomicInteger preparations = new AtomicInteger();

        Object result = Rails.run(context, before, after, onException, new Rails.RailedOperation() {
            @Override
            public void beforeAttempt() {
                preparations.incrementAndGet();
            }

            @Override
            public Object execute() {
                throw new IllegalStateException("operation failed");
            }
        });

        assertThat(result).isEqualTo(finished);
        assertThat(preparations).hasValue(1);
        assertThat(context.consumeForceFinishSignal()).isTrue();
        assertThat(context.getException()).isNull();
        assertThat(context.events).containsExactly(before, onException, after);
    }

    @Test
    void afterModelCallReplacementBecomesTheModelResult() {
        RecordingContext context = new RecordingContext();
        ModelCallInputs inputs = new ModelCallInputs();
        AssistantMessage original = new AssistantMessage("secret-value");
        AssistantMessage redacted = new AssistantMessage("[REDACTED]");
        context.setInputs(inputs);
        context.onAfter = () -> inputs.setResponse(redacted);

        Object result = runModelOperation(context, () -> {
            inputs.setResponse(original);
            return original;
        });

        assertThat(result).isSameAs(redacted);
        assertThat(context.events).containsExactly(
                AgentCallbackEvent.BEFORE_MODEL_CALL,
                AgentCallbackEvent.AFTER_MODEL_CALL
        );
    }

    private static Object runModelOperation(RecordingContext context, Rails.RailedOperation operation) {
        return Rails.run(context, AgentCallbackEvent.BEFORE_MODEL_CALL, AgentCallbackEvent.AFTER_MODEL_CALL,
                AgentCallbackEvent.ON_MODEL_EXCEPTION, operation);
    }

    private static final class RecordingContext extends AgentCallbackContext {
        private final List<AgentCallbackEvent> events = new ArrayList<>();
        private Runnable onBefore;
        private Runnable onException;
        private Runnable onAfter;

        @Override
        public void fire(AgentCallbackEvent event) {
            events.add(event);
            if (AgentCallbackEvent.BEFORE_MODEL_CALL == event && onBefore != null) {
                onBefore.run();
            }
            if ((event == AgentCallbackEvent.ON_MODEL_EXCEPTION || event == AgentCallbackEvent.ON_TOOL_EXCEPTION)
                    && onException != null) {
                onException.run();
            }
            if ((event == AgentCallbackEvent.AFTER_MODEL_CALL || event == AgentCallbackEvent.AFTER_TOOL_CALL)
                    && onAfter != null) {
                onAfter.run();
            }
        }
    }
}
