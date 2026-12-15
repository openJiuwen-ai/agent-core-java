/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.superagent;

import com.openjiuwen.harness.superagent.prompts.SuperAgentPromptTemplates;

import java.util.Set;

/**
 * Host-owned composition of the two tier prompts.
 *
 * <p>The shared Master/Worker prompt text lives in
 * {@code SuperAgentPromptTemplates} of agent-core-java; this class only adds
 * what the demo registers itself: the guarded {@code read_file} execution
 * tool on the Master and {@code list_workspace_files} on the Worker. The
 * Master's control tools are registered by {@code SuperAgentService}; the
 * Worker's command tools are registered by the service as well, so the
 * prompts only describe what each tier really owns.</p>
 */
final class DemoPrompts {

    /** The demo Master has one read-only tool, so a small per-turn call budget is enough. */
    private static final int MASTER_EXECUTION_BUDGET = 4;

    /** The only execution tool the demo registers on the Master; see {@code DemoMasterTools}. */
    private static final Set<String> MASTER_EXECUTION_TOOLS = Set.of(DemoMasterTools.READ_FILE);

    /** Guard behaviour of the demo's {@code read_file}; the shared guide does not describe it. */
    private static final String MASTER_READ_FILE_GUARD = """

            # 你的只读工具（受运行时守卫保护）
            - read_file：读取工作区内的一个文本文件（path 为相对路径）。守卫会在每次调用前做敏感路径检查：
              .env、密钥文件等凭证路径会被直接拒绝（错误码 SENSITIVE_PATH_BLOCKED）；结果中的密钥样式文本
              会被自动脱敏为 [redacted:...]。你的回复基于脱敏后的内容。

            # 工作方式补充
            - 敏感信息检查、只读探查类的请求：你亲自用 read_file 完成，不要派发给 Worker（Worker 没有
              这个工具，也看不到守卫行为）。
            """;

    /** Extra Worker tool the demo registers; see {@code WorkspaceTools}. */
    private static final String WORKER_EXTRA_TOOL =
            "- list_workspace_files：列出工作区里的文件和它们的大小。\n";

    private DemoPrompts() {
    }

    /**
     * The Master prompt; it names the execution tools only when the service registers them.
     *
     * @param withExecutionTools whether the host provides read-only execution tools
     * @return the complete Master system prompt
     */
    static String master(boolean withExecutionTools) {
        String prompt = SuperAgentPromptTemplates.master(
                withExecutionTools ? MASTER_EXECUTION_TOOLS : Set.of(), MASTER_EXECUTION_BUDGET);
        return withExecutionTools ? prompt + MASTER_READ_FILE_GUARD : prompt;
    }

    /** The Worker prompt: the shared default plus the demo's listing tool. */
    static final String WORKER = SuperAgentPromptTemplates.worker(WORKER_EXTRA_TOOL);
}
