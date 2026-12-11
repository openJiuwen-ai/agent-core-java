/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.tools;

import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;
import com.openjiuwen.core.common.logging.Loggers;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Registry of background commands started by asynchronous tools.
 *
 * <p>Responsibilities: bounded concurrency, per-command timeout, process-tree
 * cleanup, and completion notification. It deliberately does not decide what to
 * do with a completion; callers register a listener and route the outcome.</p>
 *
 * @since 0.1.17
 */
public final class AsyncProcessRegistry implements AutoCloseable {
    /** Default upper bound for concurrently running background commands. */
    public static final int DEFAULT_MAX_CONCURRENT = 4;

    /** Default timeout applied when the caller does not provide one. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(600);

    private static final int MAX_OUTPUT_CHARS = 20000;
    private static final int HALF_OUTPUT_CHARS = MAX_OUTPUT_CHARS / 2;
    private static final int MAX_COMPLETED = 64;
    private static final long KILL_GRACE_MILLIS = 2000L;

    private final int maxConcurrent;
    private final Duration defaultTimeout;
    private final Semaphore permits;
    private final ExecutorService executor;
    private final ExecutorService readerExecutor;
    private final Map<String, AsyncJob> running = new ConcurrentHashMap<>();
    private final Map<String, AsyncOutcome> completed = new LinkedHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    private volatile Consumer<AsyncOutcome> completionListener;
    private volatile boolean isClosed;

    public AsyncProcessRegistry() {
        this(DEFAULT_MAX_CONCURRENT, DEFAULT_TIMEOUT);
    }

    public AsyncProcessRegistry(int maxConcurrent, Duration defaultTimeout) {
        if (maxConcurrent <= 0) {
            throw new IllegalArgumentException("maxConcurrent must be positive");
        }
        Objects.requireNonNull(defaultTimeout, "defaultTimeout must not be null");
        this.maxConcurrent = maxConcurrent;
        this.defaultTimeout = defaultTimeout;
        this.permits = new Semaphore(maxConcurrent);
        this.executor = OpenJiuwenExecutors.newBoundedModulePool("superagent-async-exec", true);
        this.readerExecutor = OpenJiuwenExecutors.newBoundedModulePool("superagent-async-reader",
                maxConcurrent, maxConcurrent, true);
    }

    /**
     * Start a background command.
     *
     * @param command argument list; the first element is the executable
     * @param workDir working directory, or {@code null} for the process default
     * @param timeout per-command timeout, or {@code null} for the registry default
     * @return job handle with a completion future
     */
    public AsyncJob start(List<String> command, Path workDir, Duration timeout) {
        if (isClosed) {
            throw new IllegalStateException("registry is closed");
        }
        List<String> effectiveCommand = validateCommand(command);
        Duration effectiveTimeout = normalizeTimeout(timeout);
        if (!permits.tryAcquire()) {
            throw new IllegalStateException("too many background tasks, limit=" + maxConcurrent);
        }
        String handleId = nextHandleId();
        AsyncJob job = new AsyncJob(handleId, effectiveCommand, System.currentTimeMillis());
        running.put(handleId, job);
        try {
            executor.execute(() -> runJob(job, workDir, effectiveTimeout));
        } catch (RejectedExecutionException error) {
            running.remove(handleId);
            permits.release();
            throw error;
        }
        return job;
    }

    /**
     * Cancel one background command.
     *
     * @param handleId handle returned by {@link #start(List, Path, Duration)}
     * @return {@code true} when the job was running and has been asked to stop
     */
    public boolean cancel(String handleId) {
        AsyncJob job = handleId == null ? null : running.get(handleId);
        if (job == null) {
            return false;
        }
        return job.cancel("cancelled by caller");
    }

    /**
     * Cancel every running command.
     *
     * @param reason reason recorded on each outcome
     * @return number of jobs asked to stop
     */
    public int cancelAll(String reason) {
        int count = 0;
        for (AsyncJob job : running.values()) {
            if (job.cancel(reason)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Snapshot of a job that is still running.
     *
     * @param handleId handle returned by {@link #start(List, Path, Duration)}
     * @return the running snapshot, or empty when the job is unknown or finished
     */
    public Optional<AsyncJobSnapshot> runningSnapshot(String handleId) {
        AsyncJob job = handleId == null ? null : running.get(handleId);
        return job == null ? Optional.empty() : Optional.of(job.snapshot());
    }

    /**
     * Terminal outcome of a finished job, if it is still retained.
     *
     * @param handleId handle returned by {@link #start(List, Path, Duration)}
     * @return the retained outcome, or empty when unknown or already evicted
     */
    public Optional<AsyncOutcome> completedOutcome(String handleId) {
        if (handleId == null) {
            return Optional.empty();
        }
        synchronized (completed) {
            return Optional.ofNullable(completed.get(handleId));
        }
    }

    /**
     * Number of jobs currently running.
     *
     * @return active job count
     */
    public int activeCount() {
        return running.size();
    }

    public int maxConcurrent() {
        return maxConcurrent;
    }

    public void setCompletionListener(Consumer<AsyncOutcome> listener) {
        this.completionListener = listener;
    }

    @Override
    public void close() {
        if (isClosed) {
            return;
        }
        isClosed = true;
        cancelAll("registry closed");
        executor.shutdownNow();
        readerExecutor.shutdownNow();
    }

    private void runJob(AsyncJob job, Path workDir, Duration timeout) {
        BoundedOutput output = new BoundedOutput();
        long startedNanos = System.nanoTime();
        AsyncOutcome outcome = null;
        try {
            outcome = job.isCancelled()
                    ? cancelledOutcome(job, startedNanos)
                    : awaitOutcome(job, workDir, timeout, output, startedNanos);
        } catch (IOException error) {
            Loggers.AGENT.warning("background command failed to start: " + job.handleId(), error);
            outcome = new AsyncOutcome(job.handleId(), AsyncStatus.FAILED, -1, output.text(),
                    elapsedMillis(startedNanos), messageOf(error));
        } catch (InterruptedException error) {
            // No interrupt-restore here (G.CON.10): the outcome already reports "interrupted".
            outcome = new AsyncOutcome(job.handleId(), AsyncStatus.FAILED, -1, output.text(),
                    elapsedMillis(startedNanos), "interrupted");
        } catch (RuntimeException error) {
            Loggers.AGENT.warning("background command failed: " + job.handleId(), error);
            outcome = new AsyncOutcome(job.handleId(), AsyncStatus.FAILED, -1, output.text(),
                    elapsedMillis(startedNanos), messageOf(error));
        } finally {
            // Cleanup precedes completion so that await() implies the job left the running set.
            running.remove(job.handleId());
            permits.release();
            job.complete(outcome);
            recordCompleted(job);
        }
    }

    private static AsyncOutcome cancelledOutcome(AsyncJob job, long startedNanos) {
        return new AsyncOutcome(job.handleId(), AsyncStatus.CANCELLED, -1, "",
                elapsedMillis(startedNanos), "cancelled before start");
    }

    private AsyncOutcome awaitOutcome(AsyncJob job, Path workDir, Duration timeout, BoundedOutput output,
            long startedNanos) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(job.command());
        if (workDir != null) {
            builder.directory(workDir.toFile());
        }
        builder.redirectErrorStream(true);
        Process process = builder.start();
        job.attach(process);
        // The merged output stream is drained concurrently so the external process
        // cannot block on a full pipe while we wait for its exit.
        Future<?> reader = readerExecutor.submit(
                () -> readOutput(process.getInputStream(), output));
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                killTree(process);
                return new AsyncOutcome(job.handleId(), AsyncStatus.TIMED_OUT, -1,
                        output.text(), elapsedMillis(startedNanos), "timeout after " + timeout);
            }
        } catch (InterruptedException error) {
            killTree(process);
            throw error;
        }
        try {
            reader.get(KILL_GRACE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (ExecutionException error) {
            // Reader failures are logged inside readOutput; proceed with the captured output.
        } catch (TimeoutException error) {
            // The reader is still draining; proceed with what was captured, as before.
        }
        int exitCode = process.exitValue();
        AsyncStatus status = exitCode == 0 ? AsyncStatus.SUCCEEDED : AsyncStatus.FAILED;
        return new AsyncOutcome(job.handleId(), status, exitCode, output.text(),
                elapsedMillis(startedNanos), null);
    }

    private void recordCompleted(AsyncJob job) {
        AsyncOutcome outcome = job.outcome();
        if (outcome == null) {
            return;
        }
        synchronized (completed) {
            completed.put(job.handleId(), outcome);
            while (completed.size() > MAX_COMPLETED) {
                String oldest = completed.keySet().iterator().next();
                completed.remove(oldest);
            }
        }
        Consumer<AsyncOutcome> listener = completionListener;
        if (listener != null) {
            try {
                listener.accept(outcome);
            } catch (IllegalStateException | IllegalArgumentException error) {
                Loggers.AGENT.warning("background completion listener failed: " + job.handleId(), error);
            }
        }
    }

    private static void readOutput(InputStream input, BoundedOutput output) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            char[] buffer = new char[4096];
            int read;
            while ((read = reader.read(buffer)) >= 0) {
                output.append(buffer, read);
            }
        } catch (IOException error) {
            Loggers.AGENT.debug("background output reader finished: " + error.getMessage());
        }
    }

    private static void killTree(Process process) {
        process.descendants().forEach(handle -> {
            try {
                handle.destroy();
            } catch (SecurityException error) {
                Loggers.AGENT.debug("process descendant destroy failed: " + error.getMessage());
            }
        });
        process.destroy();
        try {
            process.waitFor(KILL_GRACE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            // No interrupt-restore here (G.CON.10): the force-kill below continues regardless.
        }
        process.descendants().forEach(handle -> {
            try {
                handle.destroyForcibly();
            } catch (SecurityException error) {
                Loggers.AGENT.debug("process descendant force kill failed: " + error.getMessage());
            }
        });
        process.destroyForcibly();
    }

    private static List<String> validateCommand(List<String> command) {
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }
        List<String> copy = new ArrayList<>(command.size());
        for (String part : command) {
            if (part == null) {
                throw new IllegalArgumentException("command arguments must not be null");
            }
            copy.add(part);
        }
        return Collections.unmodifiableList(copy);
    }

    private Duration normalizeTimeout(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            return defaultTimeout;
        }
        return timeout;
    }

    private String nextHandleId() {
        long value = sequence.incrementAndGet();
        return "bg-" + Long.toHexString(System.currentTimeMillis()) + "-" + value;
    }

    private static long elapsedMillis(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    private static String messageOf(Throwable error) {
        String text = error.getMessage();
        return text == null || text.isBlank() ? error.getClass().getSimpleName() : text;
    }

    /**
     * Map view for diagnostics.
     *
     * @return snapshots of all currently running jobs
     */
    public Map<String, AsyncJobSnapshot> runningSnapshots() {
        Map<String, AsyncJobSnapshot> snapshots = new LinkedHashMap<>();
        for (AsyncJob job : running.values()) {
            snapshots.put(job.handleId(), job.snapshot());
        }
        return Collections.unmodifiableMap(snapshots);
    }

    /**
     * Case-insensitive platform probe used by callers that build commands.
     *
     * @return {@code true} when running on Windows
     */
    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** Background job handle. */
    public static final class AsyncJob {
        private final String handleId;
        private final List<String> command;
        private final long startedAtMillis;
        private final CompletableFuture<AsyncOutcome> completion = new CompletableFuture<>();

        private volatile Process process;
        private volatile boolean isCancelled;

        private AsyncJob(String handleId, List<String> command, long startedAtMillis) {
            this.handleId = handleId;
            this.command = command;
            this.startedAtMillis = startedAtMillis;
        }

        public String handleId() {
            return handleId;
        }

        public List<String> command() {
            return command;
        }

        public CompletableFuture<AsyncOutcome> completion() {
            return completion;
        }

        /**
         * True when cancellation was requested before the process was attached.
         *
         * @return {@code true} when cancellation was requested before attach
         */
        public boolean isCancelled() {
            return isCancelled;
        }

        /**
         * Block until the command finishes or the wait elapses.
         *
         * @param wait maximum time to wait; {@code null} means the registry default
         * @return terminal outcome, or a timeout outcome when the wait elapsed first
         */
        public AsyncOutcome await(Duration wait) {
            Duration effective = wait == null || wait.isNegative() || wait.isZero()
                    ? DEFAULT_TIMEOUT : wait;
            try {
                return completion.get(effective.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException error) {
                return new AsyncOutcome(handleId, AsyncStatus.TIMED_OUT, -1, "",
                        System.currentTimeMillis() - startedAtMillis, "wait timed out");
            } catch (InterruptedException error) {
                // No interrupt-restore here (G.CON.10): the outcome already reports "interrupted".
                return new AsyncOutcome(handleId, AsyncStatus.FAILED, -1, "",
                        System.currentTimeMillis() - startedAtMillis, "interrupted");
            } catch (ExecutionException error) {
                return new AsyncOutcome(handleId, AsyncStatus.FAILED, -1, "",
                        System.currentTimeMillis() - startedAtMillis, messageOf(error));
            }
        }

        /**
         * Request cancellation and kill the process tree.
         *
         * @param reason reason recorded on the outcome
         * @return {@code true} when the cancellation was accepted
         */
        public boolean cancel(String reason) {
            if (completion.isDone()) {
                return false;
            }
            isCancelled = true;
            Process current = process;
            if (current != null) {
                killTree(current);
            }
            completion.complete(new AsyncOutcome(handleId, AsyncStatus.CANCELLED, -1, "",
                    System.currentTimeMillis() - startedAtMillis, reason));
            return true;
        }

        private void attach(Process value) {
            this.process = value;
            if (isCancelled) {
                killTree(value);
            }
        }

        private void complete(AsyncOutcome outcome) {
            completion.complete(outcome);
        }

        private AsyncOutcome outcome() {
            return completion.getNow(null);
        }

        private AsyncJobSnapshot snapshot() {
            return new AsyncJobSnapshot(handleId, command, startedAtMillis, isCancelled,
                    process != null);
        }
    }

    /** Non-terminal view of a running job. */
    public record AsyncJobSnapshot(String handleId, List<String> command, long startedAtMillis,
            boolean isCancelled, boolean isProcessAttached) {
    }

    /** Terminal outcome of a background command. */
    public record AsyncOutcome(String handleId, AsyncStatus status, int exitCode, String output,
            long durationMillis, String message) {
    }

    /** Terminal status values. */
    public enum AsyncStatus {
        SUCCEEDED,
        FAILED,
        TIMED_OUT,
        CANCELLED
    }

    /** Head/tail bounded output buffer. */
    private static final class BoundedOutput {
        private final StringBuilder text = new StringBuilder();

        synchronized void append(char[] buffer, int length) {
            text.append(buffer, 0, length);
            int overflow = text.length() - MAX_OUTPUT_CHARS;
            if (overflow > 0) {
                text.delete(HALF_OUTPUT_CHARS, HALF_OUTPUT_CHARS + overflow);
            }
        }

        synchronized String text() {
            return text.toString();
        }
    }
}
