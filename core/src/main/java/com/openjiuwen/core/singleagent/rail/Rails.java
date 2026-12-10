/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.singleagent.rail;

import com.openjiuwen.core.runner.callback.AbortError;
import com.openjiuwen.core.session.interaction.AgentInterrupt;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CancellationException;

/**
 * Utility holder for rail event metadata.
 *
 * <p>Mirrors Python's {@code rail} decorator support and {@code EVENT_METHOD_MAP} in
 * {@code openjiuwen/core/single_agent/rail/base.py}.</p>
 */
public final class Rails {
    private static final Map<AgentCallbackEvent, String> EVENT_METHOD_MAP = new EnumMap<>(AgentCallbackEvent.class);

    static {
        EVENT_METHOD_MAP.put(AgentCallbackEvent.BEFORE_INVOKE, "before_invoke");
        EVENT_METHOD_MAP.put(AgentCallbackEvent.AFTER_INVOKE, "after_invoke");
        EVENT_METHOD_MAP.put(AgentCallbackEvent.BEFORE_MODEL_CALL, "before_model_call");
        EVENT_METHOD_MAP.put(AgentCallbackEvent.AFTER_MODEL_CALL, "after_model_call");
        EVENT_METHOD_MAP.put(AgentCallbackEvent.ON_MODEL_EXCEPTION, "on_model_exception");
        EVENT_METHOD_MAP.put(AgentCallbackEvent.BEFORE_TOOL_CALL, "before_tool_call");
        EVENT_METHOD_MAP.put(AgentCallbackEvent.AFTER_TOOL_CALL, "after_tool_call");
        EVENT_METHOD_MAP.put(AgentCallbackEvent.ON_TOOL_EXCEPTION, "on_tool_exception");
        EVENT_METHOD_MAP.put(AgentCallbackEvent.BEFORE_TASK_ITERATION, "before_task_iteration");
        EVENT_METHOD_MAP.put(AgentCallbackEvent.AFTER_TASK_ITERATION, "after_task_iteration");
        EVENT_METHOD_MAP.put(AgentCallbackEvent.ON_USER_MESSAGE, "on_user_message");
    }

    private Rails() {
    }

    public static Map<AgentCallbackEvent, String> eventMethodMap() {
        return Map.copyOf(EVENT_METHOD_MAP);
    }

    public static Object run(AgentCallbackContext context,
                             AgentCallbackEvent before,
                             AgentCallbackEvent after,
                             AgentCallbackEvent onException,
                             RailedOperation operation) {
        int attempt = 0;
        while (true) {
            context.consumeRetryRequest();
            context.setException(null);
            // 上一轮已触发 AFTER 回调。在 try 外结束，避免 finally 为尚未开始的重试再次触发 AFTER。
            if (attempt > 0 && context.hasForceFinishRequest()) {
                return consumeForceFinishResult(context);
            }
            RuntimeException exceptionToRaise = null;
            boolean cancelled = false;
            boolean isFromOperation = false;
            Object executed = null;
            boolean executedOk = false;
            try {
                context.setRetryAttempt(attempt);
                RuntimeException preparationFailure = null;
                try {
                    operation.beforeAttempt();
                } catch (RuntimeException exception) {
                    // 保留前置回调提前结束的机会，再按原有流程处理准备异常。
                    preparationFailure = exception;
                }
                if (before != null) {
                    context.fire(before);
                }
                if (context.hasForceFinishRequest()) {
                    return consumeForceFinishResult(context);
                }
                isFromOperation = true;
                if (preparationFailure != null) {
                    throw preparationFailure;
                }
                executed = operation.execute();
                executedOk = true;
            } catch (CancellationException exception) {
                clearModelRequestHeaders(context, before);
                cancelled = true;
                throw exception;
            } catch (RuntimeException exception) {
                clearModelRequestHeaders(context, before);
                if (isFromOperation && (exception instanceof AgentInterrupt || exception instanceof AbortError)) {
                    // Human-in-the-loop interruptions raised by the model call leg are control
                    // flow, not model call failures: pass through, never reaching classification
                    // or retry. Aborts thrown by before-event callbacks still take the
                    // exception-event channel below.
                    throw exception;
                }
                exceptionToRaise = exception;
                context.setException(exception);
                if (onException != null) {
                    try {
                        context.fire(onException);
                    } catch (RuntimeException ignored) {
                        // Preserve the original exception, matching Python's callback-error masking guard.
                    }
                }
                RetryRequest retryRequest = context.consumeRetryRequest();
                if (retryRequest == null) {
                    operation.onNoRetry();
                    throw exception;
                }
                if (retryRequest.getDelaySeconds() > 0) {
                    try {
                        Thread.sleep(Math.round(retryRequest.getDelaySeconds() * 1000.0D));
                    } catch (InterruptedException interrupted) {
                        cancelled = true;
                        Thread.currentThread().interrupt();
                        throw new CancellationException("retry sleep interrupted");
                    }
                }
                exceptionToRaise = null;
                attempt++;
            } finally {
                clearModelRequestHeaders(context, before);
                if (after != null && !cancelled) {
                    try {
                        context.fire(after);
                    } catch (RuntimeException callbackException) {
                        if (exceptionToRaise == null) {
                            throw callbackException;
                        }
                    }
                }
            }
            if (executedOk) {
                return preferRewrittenModelResponse(context, before, executed);
            }
        }
    }

    /**
     * Honor an {@code afterModelCall} rail that replaced {@link ModelCallInputs#getResponse()}.
     * In-place edits of the original response object are already visible to the caller.
     */
    private static Object preferRewrittenModelResponse(AgentCallbackContext context, AgentCallbackEvent before,
                                                       Object executed) {
        if (before == AgentCallbackEvent.BEFORE_MODEL_CALL
                && context != null
                && context.getInputs() instanceof ModelCallInputs inputs
                && inputs.getResponse() != null
                && inputs.getResponse() != executed) {
            return inputs.getResponse();
        }
        return executed;
    }

    private static Object consumeForceFinishResult(AgentCallbackContext context) {
        ForceFinishRequest request = context.consumeForceFinish();
        return request == null ? null : request.getResult();
    }

    private static void clearModelRequestHeaders(AgentCallbackContext context, AgentCallbackEvent before) {
        if (before == AgentCallbackEvent.BEFORE_MODEL_CALL
                && context != null
                && context.getInputs() instanceof ModelCallInputs modelCallInputs) {
            modelCallInputs.consumeRequestHeaders();
        }
    }

    /**
     * Callable body wrapped by {@link Rails#run}.
     *
     * <p>Mirrors Python's wrapped callable accepted by {@code rail} in
     * {@code openjiuwen/core/single_agent/rail/base.py}.</p>
     */
    @FunctionalInterface
    public interface RailedOperation {
        Object execute();

        /**
         * 在前置回调之前准备本次尝试的输入。
         * 这里在before_model_call之前重建上下文
         */
        default void beforeAttempt() {
        }

        /**
         * Called after the exception event declines another retry and before the original failure is rethrown.
         */
        default void onNoRetry() {
        }
    }
}
