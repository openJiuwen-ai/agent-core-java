/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop.sandbox.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * Request payload for {@code POST /api/v1/sandboxes/{id}/exec_background}.
 *
 * <p>The service does not honor a per-job runtime limit, so no timeout field is sent.</p>
 *
 * @since 0.1.19
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SandboxBackgroundJobRequest(
        List<String> command,
        @JsonProperty("job_id") String jobId,
        String workdir,
        Map<String, String> env,
        String stdin) {
}
