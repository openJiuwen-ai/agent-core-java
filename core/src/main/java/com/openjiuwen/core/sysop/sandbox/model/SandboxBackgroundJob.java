/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * Background job state returned by the JiuwenBox sandbox service.
 *
 * <p>Both the start response ({@code BackgroundExecResult}) and the status
 * response ({@code BackgroundJobStatus}) map onto this type; fields absent from
 * a given response remain {@code null}.</p>
 *
 * @since 0.1.19
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SandboxBackgroundJob(
        @JsonProperty("job_id") String jobId,
        @JsonProperty("sandbox_id") String sandboxId,
        List<String> command,
        Long pid,
        @JsonProperty("running") Boolean isRunning,
        @JsonProperty("exit_code") Integer exitCode,
        @JsonProperty("started_at") String startedAt,
        @JsonProperty("finished_at") String finishedAt,
        String stdout,
        String stderr,
        String workdir,
        @JsonProperty("started") Boolean isStarted,
        @JsonProperty("error_message") String errorMessage,
        @JsonProperty("stdout_redirected") Boolean isStdoutRedirected,
        @JsonProperty("stderr_redirected") Boolean isStderrRedirected) {
}
