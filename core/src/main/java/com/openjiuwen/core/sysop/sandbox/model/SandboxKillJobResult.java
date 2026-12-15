/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Result of requesting termination of a background job.
 *
 * @since 0.1.19
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SandboxKillJobResult(
        @JsonProperty("job_id") String jobId,
        boolean killed,
        String reason,
        @JsonProperty("exit_code") Integer exitCode) {
}
