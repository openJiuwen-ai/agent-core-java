/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.model;

import com.openjiuwen.harness.subagent_runtime.status.SubagentStatus;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Control-layer wait response shape.
 *
 * <p>Mirrors {@code WaitResult} in {@code openjiuwen/harness/subagent_runtime/models.py}. Maps keep
 * the requested order so a caller iterating the result sees the ids it asked for.</p>
 *
 * @param statuses status of every requested id, including ones that do not exist
 * @param results final answer of every id that reached {@code COMPLETED} with non-empty output
 * @param outputFiles output file path of every id whose latest answered turn wrote one
 * @param timedOut {@code true} when at least one status is still not final
 * @since 0.1.19
 */
public record WaitResult(Map<String, SubagentStatus> statuses, Map<String, String> results,
        Map<String, String> outputFiles, boolean timedOut) {

    /**
     * Creates an immutable copy of the given maps.
     */
    public WaitResult {
        statuses = statuses == null
                ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(statuses));
        results = results == null
                ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(results));
        outputFiles = outputFiles == null
                ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(outputFiles));
    }
}
