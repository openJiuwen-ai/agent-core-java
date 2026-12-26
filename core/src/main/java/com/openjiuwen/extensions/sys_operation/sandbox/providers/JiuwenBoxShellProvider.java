/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.extensions.sys_operation.sandbox.providers;

import com.openjiuwen.core.common.concurrent.OpenJiuwenExecutors;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.BaseShellOperation;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdBackgroundData;
import com.openjiuwen.core.sysop.result.ExecuteCmdBackgroundResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdChunkData;
import com.openjiuwen.core.sysop.result.ExecuteCmdData;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdStreamResult;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxLifecycleProvider;
import com.openjiuwen.core.sysop.sandbox.model.SandboxBackgroundJob;
import com.openjiuwen.core.sysop.sandbox.model.SandboxInfo;
import com.openjiuwen.core.sysop.sandbox.model.SandboxKillJobResult;
import com.openjiuwen.core.sysop.sandbox.providers.BaseShellProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;

/**
 * Mirrors Python's {@code JiuwenBoxShellProvider} in
 * {@code openjiuwen/extensions/sys_operation/sandbox/providers/jiuwenbox.py}.
 */
public class JiuwenBoxShellProvider extends BaseShellProvider implements SandboxLifecycleProvider {

    private static final Executor IO_EXECUTOR =
            OpenJiuwenExecutors.newBoundedModulePool("jiuwenbox-shell-provider-io", true);

    private final JiuwenBoxProviderSupport.ProviderState state;

    public JiuwenBoxShellProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
        super(endpoint, config);
        this.state = new JiuwenBoxProviderSupport.ProviderState(endpoint, config);
    }

    @Override
    public String getSandboxId() {
        return state.currentSandboxId();
    }

    @Override
    public String getSandboxBaseUrl() {
        return state.baseUrl();
    }

    @Override
    public CompletableFuture<Void> deleteSandbox(String sandboxId) {
        return state.deleteSandbox(sandboxId, IO_EXECUTOR);
    }

    @Override
    public CompletableFuture<SandboxInfo> describeSandbox(String sandboxId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return state.describe(sandboxId);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        }, IO_EXECUTOR);
    }

    @Override
    public CompletableFuture<SandboxInfo> startSandbox(String sandboxId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return state.startAndAwait(sandboxId);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        }, IO_EXECUTOR);
    }

    @Override
    public CompletableFuture<SandboxInfo> stopSandbox(String sandboxId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return state.stopSandbox(sandboxId);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        }, IO_EXECUTOR);
    }

    @Override
    public CompletableFuture<SandboxInfo> restartSandbox(String sandboxId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return state.restartAndAwait(sandboxId);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        }, IO_EXECUTOR);
    }

    /**
     * Launches a background command through {@code POST /exec_background}.
     *
     * <p>{@code grace} is inherited from the shared shell contract, where the local provider
     * waits that long to detect an early failure. The jiuwenbox service has no such
     * handshake, so {@code grace} is ignored in sandbox mode: it neither delays the response
     * nor bounds the lifetime of the background job. Callers must rely on job status queries
     * ({@link #getBackgroundJob(String)}) to detect failures.</p>
     *
     * @param command command line executed inside the sandbox
     * @param cwd working directory, {@code null} or {@code .} means the sandbox default
     * @param environment extra environment variables, or {@code null}
     * @param grace early-failure window, ignored by the sandbox backend
     * @param shellType requested shell type, ignored by the sandbox backend
     * @return a future completed with the job id and redirect flags
     */
    public CompletableFuture<ExecuteCmdBackgroundResult> executeCmdBackground(
            String command,
            String cwd,
            Map<String, String> environment,
            double grace,
            BaseShellOperation.ShellType shellType) {
        return CompletableFuture.supplyAsync(() -> {
            if (command == null || command.isBlank()) {
                return JiuwenBoxProviderSupport.buildShellErrorResult(
                        "execute_cmd_background",
                        "command can not be empty",
                        ExecuteCmdBackgroundResult.class);
            }
            try {
                SandboxBackgroundJob job = state.execBackground(
                        command, cwd, environment, null);
                ExecuteCmdBackgroundData data = ExecuteCmdBackgroundData.builder()
                        .command(command)
                        .cwd(cwd == null ? "." : cwd)
                        .jobId(job.jobId())
                        .pid(job.pid() == null ? null : job.pid().intValue())
                        .isStarted(job.isStarted())
                        .isStdoutRedirected(job.isStdoutRedirected())
                        .isStderrRedirected(job.isStderrRedirected())
                        .build();
                return new ExecuteCmdBackgroundResult(
                        StatusCode.SUCCESS.getCode(), StatusCode.SUCCESS.getErrmsg(), data);
            } catch (Exception exception) {
                return JiuwenBoxProviderSupport.buildShellErrorResult(
                        "execute_cmd_background",
                        JiuwenBoxProviderSupport.exceptionReason(exception),
                        ExecuteCmdBackgroundResult.class);
            }
        }, IO_EXECUTOR);
    }

    /**
     * Returns the state of one background job.
     *
     * @param jobId provider job ID
     * @return a future completed with the job snapshot
     * @since 0.1.19
     */
    public CompletableFuture<SandboxBackgroundJob> getBackgroundJob(String jobId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return state.getBackgroundJob(jobId);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        }, IO_EXECUTOR);
    }

    /**
     * Lists background jobs of the current sandbox.
     *
     * @param isRunningOnly when {@code true}, only running jobs are returned
     * @return a future completed with the job snapshots
     * @since 0.1.19
     */
    public CompletableFuture<List<SandboxBackgroundJob>> listBackgroundJobs(Boolean isRunningOnly) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return state.listBackgroundJobs(Boolean.TRUE.equals(isRunningOnly));
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        }, IO_EXECUTOR);
    }

    /**
     * Requests termination of one background job.
     *
     * @param jobId provider job ID
     * @param signal POSIX signal number, defaults to 15 when not positive
     * @return a future completed with the kill result
     * @since 0.1.19
     */
    public CompletableFuture<SandboxKillJobResult> killBackgroundJob(String jobId, Integer signal) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return state.killBackgroundJob(jobId, signal);
            } catch (Exception exception) {
                throw new CompletionException(exception);
            }
        }, IO_EXECUTOR);
    }

    @Override
    public CompletableFuture<ExecuteCmdResult> executeCmd(
            String command,
            String cwd,
            Integer timeoutSeconds,
            Map<String, String> environment,
            Map<String, Object> options) {
        return CompletableFuture.supplyAsync(() -> {
            if (command == null || command.isBlank()) {
                return JiuwenBoxProviderSupport.buildShellErrorResult(
                        "execute_cmd",
                        "command can not be empty",
                        ExecuteCmdResult.class);
            }
            String workdir = cwd == null || ".".equals(cwd) ? null : cwd;
            Integer execTimeout = timeoutSeconds != null && timeoutSeconds > 0 ? timeoutSeconds : null;
            Map<String, Object> extraParams = state.launcherExtraParams();
            List<String> excludePatterns = JiuwenBoxProviderSupport.readExcludedCommands(extraParams);
            boolean fallbackOnFailure = extraParams.get("fallback_on_failure") instanceof Boolean bool && bool;

            if (JiuwenBoxProviderSupport.commandMatchesExclude(command, excludePatterns)) {
                JiuwenBoxProviderSupport.LocalProcessResult localResult = JiuwenBoxProviderSupport.runLocalSubprocess(
                        JiuwenBoxProviderSupport.shellCommand(command),
                        workdir,
                        environment,
                        execTimeout,
                        null);
                return wrapLocalResult(command, cwd, timeoutSeconds, localResult);
            }

            try {
                Map<String, Object> result = state.executeWithSandboxRetry(
                        sandboxId -> state.getClient().exec(
                                sandboxId,
                                JiuwenBoxProviderSupport.shellCommand(command),
                                workdir,
                                execTimeout,
                                environment,
                                null));
                ExecuteCmdData data = ExecuteCmdData.builder()
                        .command(command)
                        .cwd(cwd == null ? "." : cwd)
                        .stdout(Optional.ofNullable((String) result.get("stdout")).orElse(""))
                        .stderr(Optional.ofNullable((String) result.get("stderr")).orElse(""))
                        .exitCode(JiuwenBoxProviderSupport.asInt(result.get("exit_code"), 0))
                        .build();
                if (data.getExitCode() == 124) {
                    return JiuwenBoxProviderSupport.buildShellErrorResult(
                            "execute_cmd",
                            "execution timeout after " + timeoutSeconds + " seconds",
                            ExecuteCmdResult.class,
                            data);
                }
                if (data.getExitCode() != 0 && fallbackOnFailure) {
                    JiuwenBoxProviderSupport.LocalProcessResult localResult = JiuwenBoxProviderSupport.runLocalSubprocess(
                            JiuwenBoxProviderSupport.shellCommand(command),
                            workdir,
                            environment,
                            execTimeout,
                            null);
                    return wrapLocalResult(command, cwd, timeoutSeconds, localResult);
                }
                ExecuteCmdResult shellResult = new ExecuteCmdResult();
                shellResult.setCode(StatusCode.SUCCESS.getCode());
                shellResult.setMessage(StatusCode.SUCCESS.getErrmsg());
                shellResult.setData(data);
                return shellResult;
            } catch (Exception exception) {
                if (fallbackOnFailure) {
                    JiuwenBoxProviderSupport.LocalProcessResult localResult = JiuwenBoxProviderSupport.runLocalSubprocess(
                            JiuwenBoxProviderSupport.shellCommand(command),
                            workdir,
                            environment,
                            execTimeout,
                            null);
                    return wrapLocalResult(command, cwd, timeoutSeconds, localResult);
                }
                return JiuwenBoxProviderSupport.buildShellErrorResult(
                        "execute_cmd",
                        JiuwenBoxProviderSupport.exceptionReason(exception),
                        ExecuteCmdResult.class);
            }
        }, IO_EXECUTOR);
    }

    @Override
    public Flow.Publisher<ExecuteCmdStreamResult> executeCmdStream(
            String command,
            String cwd,
            Integer timeoutSeconds,
            Map<String, String> environment,
            Map<String, Object> options) {
        return AioProviderSupport.asyncPublisher(publisher -> {
            ExecuteCmdResult result = executeCmd(command, cwd, timeoutSeconds, environment, options).join();
            if (result.getCode() != StatusCode.SUCCESS.getCode()) {
                publisher.submit(JiuwenBoxProviderSupport.buildShellErrorResult(
                        "execute_cmd_stream",
                        result.getMessage(),
                        ExecuteCmdStreamResult.class,
                        ExecuteCmdChunkData.builder().chunkIndex(0).exitCode(-1).build()));
                return;
            }

            List<Chunk> chunks = new ArrayList<>();
            addSplitLines(chunks, result.getData() == null ? "" : result.getData().getStdout(), "stdout");
            addSplitLines(chunks, result.getData() == null ? "" : result.getData().getStderr(), "stderr");
            for (int index = 0; index < chunks.size(); index++) {
                Chunk chunk = chunks.get(index);
                ExecuteCmdStreamResult streamResult = new ExecuteCmdStreamResult();
                streamResult.setCode(StatusCode.SUCCESS.getCode());
                streamResult.setMessage("Get " + chunk.type() + " stream successfully");
                streamResult.setData(ExecuteCmdChunkData.builder()
                        .text(chunk.text())
                        .type(chunk.type())
                        .chunkIndex(index)
                        .build());
                publisher.submit(streamResult);
            }
            ExecuteCmdStreamResult finalResult = new ExecuteCmdStreamResult();
            finalResult.setCode(StatusCode.SUCCESS.getCode());
            finalResult.setMessage("Command executed successfully");
            finalResult.setData(ExecuteCmdChunkData.builder()
                    .chunkIndex(chunks.size())
                    .exitCode(result.getData() == null ? 0 : result.getData().getExitCode())
                    .build());
            publisher.submit(finalResult);
        });
    }

    private ExecuteCmdResult wrapLocalResult(
            String command,
            String cwd,
            Integer timeoutSeconds,
            JiuwenBoxProviderSupport.LocalProcessResult localResult) {
        ExecuteCmdData data = ExecuteCmdData.builder()
                .command(command)
                .cwd(cwd == null ? "." : cwd)
                .stdout(localResult.stdout())
                .stderr(localResult.stderr())
                .exitCode(localResult.exitCode())
                .build();
        if (localResult.exitCode() == 124) {
            return JiuwenBoxProviderSupport.buildShellErrorResult(
                    "execute_cmd",
                    "execution timeout after " + timeoutSeconds + " seconds (local fallback)",
                    ExecuteCmdResult.class,
                    data);
        }
        ExecuteCmdResult result = new ExecuteCmdResult();
        result.setCode(StatusCode.SUCCESS.getCode());
        result.setMessage(StatusCode.SUCCESS.getErrmsg());
        result.setData(data);
        return result;
    }

    private void addSplitLines(List<Chunk> chunks, String content, String type) {
        if (content == null || content.isEmpty()) {
            return;
        }
        int start = 0;
        while (start < content.length()) {
            int lineEnd = content.indexOf('\n', start);
            String line;
            if (lineEnd >= 0) {
                line = content.substring(start, lineEnd + 1);
                start = lineEnd + 1;
            } else {
                line = content.substring(start);
                start = content.length();
            }
            chunks.add(new Chunk(line, type));
        }
    }

    private record Chunk(String text, String type) {
    }
}
