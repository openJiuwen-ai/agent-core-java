/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.common.task_manager;

import com.openjiuwen.core.common.constants.TimeoutConstants;
import com.openjiuwen.core.common.exception.ExecutionError;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.common.logging.Loggers;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

/**
 * Coroutine task data model.
 *
 * <p>Mirrors Python's {@code Task} in
 * {@code openjiuwen/core/common/task_manager/task.py}.</p>
 */
public class Task {

    private final String taskId;
    private String name;
    private String group;
    private String parentTaskId;
    private volatile TaskStatus status = TaskStatus.PENDING;
    private Double timeout;
    private Instant createdAt = Instant.now();
    private Instant startedAt;
    private Instant finishedAt;
    private Object result;
    private Throwable exception;
    private Map<String, Object> metadata = new LinkedHashMap<>();
    private String cancelledBy;
    private String cancelReason;
    private final CompletableFuture<Object> doneFuture = new CompletableFuture<>();
    private volatile CompletableFuture<?> executionFuture;

    public Task(String taskId) {
        this(taskId, null, null, null, Map.of());
    }

    public Task(String taskId, String name, String group, Double timeout, Map<String, Object> metadata) {
        this.taskId = Objects.requireNonNull(taskId, "taskId must not be null");
        this.name = name;
        this.group = group;
        this.timeout = timeout;
        this.metadata = metadata == null ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata);
    }

    public boolean isTerminal() {
        return status != null && status.isTerminal();
    }

    public String getDisplayName() {
        return name == null || name.isBlank() ? taskId.substring(0, Math.min(8, taskId.length())) : name;
    }

    public String getError() {
        return exception == null ? null : exception.getMessage();
    }

    public CompletableFuture<Object> waitForCompletion() {
        return doneFuture;
    }

    public CompletableFuture<Object> waitResult() {
        return waitForCompletion();
    }

    public Object waitForResult() throws Exception {
        try {
            return doneFuture.get(TimeoutConstants.futureMs(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof Exception checkedException) {
                throw checkedException;
            }
            throw new RuntimeException(cause);
        } catch (TimeoutException exception) {
            Loggers.PERFORMANCE.warning(
                    "Task.waitForResult future get timeout after {}ms, task_id={}",
                    TimeoutConstants.futureMs(), taskId);
            cancel(false, "wait_for_future_timeout", "task_manager");
            throw new ExecutionError(
                    StatusCode.TASK_WAIT_FOR_FUTURE_TIMEOUT,
                    Map.of("timeout", TimeoutConstants.futureMs(), "task_id", taskId));
        }
    }

    public boolean cancel() {
        return cancel(false, "manual_cancel", null);
    }

    public boolean cancel(boolean cascade, String reason, String cancelledBy) {
        if (isTerminal()) {
            return false;
        }
        boolean cancelled = TaskManager.getInstance().cancelTask(taskId, reason == null ? "manual_cancel" : reason,
                cancelledBy);
        if (cancelled && cascade) {
            TaskManager.getInstance().cascadeCancel(taskId, "parent_cancelled");
        }
        return cancelled;
    }

    public boolean abort(String reason) {
        if (executionFuture == null || executionFuture.isDone()) {
            return false;
        }
        return markCancelled(reason == null ? "manual_cancel" : reason, cancelledBy);
    }

    public CompletableFuture<Object> execute(Callable<?> callable,
                                             BiConsumer<Task, String> callbackTrigger,
                                             boolean shouldCatchExceptions) {
        return execute(callable, callbackTrigger, shouldCatchExceptions, ForkJoinPool.commonPool());
    }

    public CompletableFuture<Object> execute(Callable<?> callable,
                                             BiConsumer<Task, String> callbackTrigger,
                                             boolean shouldCatchExceptions,
                                             Executor executor) {
        Objects.requireNonNull(callable, "callable");
        Executor actualExecutor = executor == null ? ForkJoinPool.commonPool() : executor;
        CompletableFuture<Object> future = CompletableFuture.supplyAsync(
                () -> executeCore(callable, callbackTrigger, shouldCatchExceptions), actualExecutor);
        setExecutionFuture(future);
        return future;
    }

    void start() {
        synchronized (this) {
            if (isTerminal()) {
                return;
            }
            status = TaskStatus.RUNNING;
            startedAt = Instant.now();
        }
    }

    void complete(Object value) {
        synchronized (this) {
            if (isTerminal()) {
                return;
            }
            result = value;
            status = TaskStatus.COMPLETED;
            finishedAt = Instant.now();
        }
        doneFuture.complete(value);
    }

    void fail(Throwable throwable) {
        synchronized (this) {
            if (isTerminal()) {
                return;
            }
            exception = throwable;
            status = TaskStatus.FAILED;
            finishedAt = Instant.now();
        }
        doneFuture.completeExceptionally(throwable);
    }

    boolean markCancelled(String reason, String byTaskId) {
        synchronized (this) {
            if (isTerminal()) {
                return false;
            }
            status = TaskStatus.CANCELLED;
            cancelReason = reason == null ? "manual_cancel" : reason;
            cancelledBy = byTaskId;
            finishedAt = Instant.now();
        }
        if (!doneFuture.isDone()) {
            doneFuture.completeExceptionally(new CancellationException(cancelReason));
        }
        return true;
    }

    void markTimeout() {
        synchronized (this) {
            if (isTerminal()) {
                return;
            }
            status = TaskStatus.TIMEOUT;
            exception = new java.util.concurrent.TimeoutException("Task timeout");
            finishedAt = Instant.now();
        }
        doneFuture.completeExceptionally(exception);
    }

    void setExecutionFuture(CompletableFuture<?> future) {
        executionFuture = future;
    }

    public void setFuture(CompletableFuture<?> future) {
        setExecutionFuture(future);
    }

    static Throwable unwrap(Throwable throwable) {
        if (throwable instanceof CompletionException completionException && completionException.getCause() != null) {
            return completionException.getCause();
        }
        return throwable;
    }

    private Object executeCore(Callable<?> callable, BiConsumer<Task, String> callbackTrigger,
                               boolean shouldCatchExceptions) {
        TaskContext.ContextToken<String> token = TaskContext.setCurrentTaskId(taskId);
        start();
        try {
            if (isTerminal()) {
                // Cancel/timeout won the race before RUNNING was published; do not run work.
                return finishIfAlreadyTerminal(shouldCatchExceptions);
            }
            trigger(callbackTrigger, "running");
            Object value = callable.call();
            completeFromExecute(value, callbackTrigger);
            return value;
        } catch (CancellationException cancellation) {
            cancelFromExecute(callbackTrigger);
            if (shouldCatchExceptions) {
                return result;
            }
            throw cancellation;
        } catch (TimeoutException timeoutException) {
            timeoutFromExecute(callbackTrigger);
            if (shouldCatchExceptions) {
                return result;
            }
            throw new CompletionException(timeoutException);
        } catch (InterruptedException interrupted) {
            // Cooperative cancel: convert interrupt into task cancellation without Thread.interrupt().
            cancelFromExecute(callbackTrigger);
            if (shouldCatchExceptions) {
                return result;
            }
            throw new CancellationException(cancelReason == null ? "manual_cancel" : cancelReason);
        } catch (Exception exception) {
            failFromExecute(exception, callbackTrigger);
            if (shouldCatchExceptions) {
                return result;
            }
            throw new CompletionException(exception);
        } finally {
            TaskContext.resetCurrentTaskId(token);
        }
    }

    private Object finishIfAlreadyTerminal(boolean shouldCatchExceptions) {
        if (shouldCatchExceptions) {
            return result;
        }
        if (status == TaskStatus.CANCELLED) {
            throw new CancellationException(cancelReason == null ? "manual_cancel" : cancelReason);
        }
        if (exception != null) {
            throw new CompletionException(exception);
        }
        return result;
    }

    private void completeFromExecute(Object value, BiConsumer<Task, String> callbackTrigger) {
        synchronized (this) {
            if (isTerminal()) {
                return;
            }
            result = value;
            status = TaskStatus.COMPLETED;
            finishedAt = Instant.now();
        }
        trigger(callbackTrigger, "completed");
        doneFuture.complete(value);
    }

    private void failFromExecute(Throwable throwable, BiConsumer<Task, String> callbackTrigger) {
        synchronized (this) {
            if (isTerminal()) {
                return;
            }
            exception = throwable;
            status = TaskStatus.FAILED;
            finishedAt = Instant.now();
        }
        trigger(callbackTrigger, "failed");
        doneFuture.completeExceptionally(throwable);
    }

    private void cancelFromExecute(BiConsumer<Task, String> callbackTrigger) {
        synchronized (this) {
            if (isTerminal()) {
                return;
            }
            status = TaskStatus.CANCELLED;
            cancelReason = cancelReason == null ? "manual_cancel" : cancelReason;
            finishedAt = Instant.now();
        }
        trigger(callbackTrigger, "cancelled");
        doneFuture.completeExceptionally(new CancellationException(cancelReason));
    }

    private void timeoutFromExecute(BiConsumer<Task, String> callbackTrigger) {
        synchronized (this) {
            if (isTerminal()) {
                return;
            }
            status = TaskStatus.TIMEOUT;
            exception = new TimeoutException("Task timeout");
            finishedAt = Instant.now();
        }
        trigger(callbackTrigger, "timeout");
        doneFuture.completeExceptionally(exception);
    }

    private void trigger(BiConsumer<Task, String> callbackTrigger, String status) {
        if (callbackTrigger != null) {
            callbackTrigger.accept(this, status);
        }
    }

    public String getTaskId() {
        return taskId;
    }

    public String getName() {
        return name;
    }

    public String getGroup() {
        return group;
    }

    public String getParentTaskId() {
        return parentTaskId;
    }

    public void setParentTaskId(String parentTaskId) {
        this.parentTaskId = parentTaskId;
    }

    public TaskStatus getStatus() {
        return status;
    }

    public Double getTimeout() {
        return timeout;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public Object getResult() {
        return result;
    }

    public Throwable getException() {
        return exception;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public String getCancelledBy() {
        return cancelledBy;
    }

    public void setCancelledBy(String cancelledBy) {
        this.cancelledBy = cancelledBy;
    }

    public String getCancelReason() {
        return cancelReason;
    }

    public void setCancelReason(String cancelReason) {
        this.cancelReason = cancelReason;
    }

    public CompletableFuture<?> getExecutionFuture() {
        return executionFuture;
    }

    public CompletableFuture<?> getFuture() {
        return executionFuture == null ? doneFuture : executionFuture;
    }

    @Override
    public int hashCode() {
        return taskId.hashCode();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Task task && taskId.equals(task.taskId);
    }
}
