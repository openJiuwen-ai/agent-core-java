/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.prompts;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.harness.superagent.master.MasterExecutionGuard;
import com.openjiuwen.harness.superagent.master.MasterTools;

import org.junit.jupiter.api.Test;

import java.util.Set;

/**
 * Contract tests of the shared SuperAgent prompt templates.
 *
 * <p>The tests pin the prompts to the runtime they describe: tool names are
 * asserted through the {@link MasterTools} constants and the guard error
 * codes through the {@link MasterExecutionGuard} constants, so renaming a
 * tool or code breaks the build instead of silently drifting the prompts.</p>
 *
 * @since 0.1.18
 */
class SuperAgentPromptTemplatesTest {

    @Test
    void masterWithoutExecutionToolsListsControlToolsOnly() {
        String prompt = SuperAgentPromptTemplates.master(Set.of(), 0);

        assertThat(prompt).contains(MasterTools.DISPATCH_TASK, MasterTools.REPLY_USER, MasterTools.ASK_USER,
                MasterTools.CANCEL_WORKER, MasterTools.LIST_WORKERS, MasterTools.SEND_FILE_TO_USER);
        assertThat(prompt).doesNotContain("## 直接执行工具");
        assertThat(prompt).doesNotContain("# 直接执行规则");
        assertThat(prompt).doesNotContain("预计不超过");
        assertThat(prompt).doesNotContain("MEMORY (your personal notes)");
        assertThat(prompt).contains("你不亲自执行任务，需要执行的工作一律派发给 Worker。");
    }

    @Test
    void masterWithExecutionToolsDescribesOnlyRegisteredTools() {
        String prompt = SuperAgentPromptTemplates.master(Set.of("read_file", "web_free_search"), 4);

        assertThat(prompt).contains("## 直接执行工具");
        assertThat(prompt).contains("每轮最多调用 4 次");
        assertThat(prompt).contains("`read_file`：读取当前工作区里的一个文本文件");
        assertThat(prompt).contains("`web_free_search`：搜索公开网页");
        assertThat(prompt).doesNotContain("`list_files`");
        assertThat(prompt).contains("预计不超过 4 次工具调用");
        assertThat(prompt).contains(MasterExecutionGuard.BUDGET_EXCEEDED, MasterExecutionGuard.TOOL_TIMEOUT,
                MasterExecutionGuard.SENSITIVE_PATH_BLOCKED, MasterExecutionGuard.EXECUTION_UNAVAILABLE);
        assertThat(prompt).contains("你可以亲自完成的工作，以“你的工具”里列出的直接执行工具为限。");
    }

    @Test
    void masterInsertsMemorySectionBeforeRoutingRules() {
        String memory = "# 记忆\n\n- 记忆内容。\n\n";
        String prompt = SuperAgentPromptTemplates.master(Set.of(), 0, memory);

        assertThat(prompt).contains("记忆内容");
        assertThat(prompt.indexOf("记忆内容")).isGreaterThan(prompt.indexOf(MasterTools.SEND_FILE_TO_USER));
        assertThat(prompt.indexOf("记忆内容")).isLessThan(prompt.indexOf("# 任务分流"));
    }

    @Test
    void masterWithoutMemorySectionOmitsIt() {
        String prompt = SuperAgentPromptTemplates.master(Set.of("read_file"), 1, "  \n");

        assertThat(prompt).doesNotContain("# 记忆");
    }

    @Test
    void workerResponseRulesReplaceUserFacingContract() {
        String rules = SuperAgentPromptTemplates.workerResponseRules();

        assertThat(rules).contains("# 输入说明");
        assertThat(rules).contains("你收到的消息是 Master 派发的任务说明");
        assertThat(rules).contains("交付文件：<绝对路径>");
        assertThat(rules).contains("不要调用 `send_file_to_user`");
        assertThat(rules).contains("最终结果不需要调用 `worker_report`");
    }

    @Test
    void workerPromptNamesCommandToolsRuntimeFramingAndContract() {
        String prompt = SuperAgentPromptTemplates.worker("- list_workspace_files：列出工作区里的文件和它们的大小。\n");

        assertThat(prompt).contains("- exec：在后台运行一条命令");
        assertThat(prompt).contains("- task_status：用 handle_id 查询一条后台命令的状态");
        assertThat(prompt).contains("- task_stop：用 handle_id 取消一条后台命令");
        assertThat(prompt).contains("- worker_report：随时向 Master 汇报进度");
        assertThat(prompt).contains("- list_workspace_files：列出工作区里的文件和它们的大小。");
        assertThat(prompt).contains("[BACKGROUND RESULT <handle_id>]");
        assertThat(prompt).contains("[STEERING]");
        assertThat(prompt).endsWith(SuperAgentPromptTemplates.workerResponseRules());
    }

    @Test
    void defaultWorkerPromptAddsNoHostTool() {
        assertThat(SuperAgentPromptTemplates.worker()).doesNotContain("list_workspace_files");
        assertThat(SuperAgentPromptTemplates.worker(null)).isEqualTo(SuperAgentPromptTemplates.worker());
    }
}
