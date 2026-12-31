/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime.tools;

import java.util.Collection;

/**
 * Seam for tools that can dispatch subagents and therefore carry a dispatch allowlist.
 *
 * <p>Python's {@code SubagentListTool} duck-types its bound dispatchers with
 * {@code isinstance(tool, (SubagentSpawnTool, TaskTool))} and reads their
 * {@code allowed_subagent_types} attribute. Java has no duck typing, so the shared attribute lives
 * behind this interface; both {@link SubagentSpawnTool} and the existing {@code task_tool} can
 * implement it independently.</p>
 *
 * @since 0.1.19
 */
public interface SubagentDispatchTool {

    /**
     * Returns the subagent types this tool may dispatch to.
     *
     * @return allowlist, or {@code null} when every configured type is dispatchable
     */
    Collection<String> allowedSubagentTypes();
}
