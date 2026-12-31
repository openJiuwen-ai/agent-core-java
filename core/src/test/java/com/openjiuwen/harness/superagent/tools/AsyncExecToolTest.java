/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.tools;

import com.openjiuwen.harness.tools.ToolOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class AsyncExecToolTest {

    @TempDir
    Path tempDir;

    @Test
    void shellStringIsRejected() throws Exception {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry()) {
            AsyncExecTool tool = new AsyncExecTool(registry);

            Object result = tool.invoke(Map.of("command", "echo hello"), Map.of());

            ToolOutput output = (ToolOutput) result;
            assertThat(output.isSuccess()).isFalse();
            assertThat(output.getError()).contains("argument list");
        }
    }

    @Test
    void missingCommandIsRejected() throws Exception {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry()) {
            AsyncExecTool tool = new AsyncExecTool(registry);

            Object result = tool.invoke(Map.of(), Map.of());

            assertThat(((ToolOutput) result).isSuccess()).isFalse();
        }
    }

    @Test
    void waitModeReturnsCommandOutput() throws Exception {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry()) {
            AsyncExecTool tool = new AsyncExecTool(registry);

            Object result = tool.invoke(Map.of(
                    "command", javaVersionCommand(),
                    "workdir", tempDir.toString(),
                    "wait", true,
                    "timeout_seconds", 30), Map.of());

            ToolOutput output = (ToolOutput) result;
            assertThat(output.isSuccess()).isTrue();
            assertThat(String.valueOf(output.getData())).contains("succeeded");
        }
    }

    @Test
    void asyncModeReturnsHandleAndCompletes() throws Exception {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry()) {
            CountDownLatch latch = new CountDownLatch(1);
            registry.setCompletionListener(outcome -> latch.countDown());
            AsyncExecTool tool = new AsyncExecTool(registry);

            Object result = tool.invoke(Map.of(
                    "command", javaVersionCommand(),
                    "workdir", tempDir.toString()), Map.of());

            ToolOutput output = (ToolOutput) result;
            assertThat(output.isSuccess()).isTrue();
            Map<?, ?> payload = (Map<?, ?>) output.getData();
            assertThat(payload.get("status")).isEqualTo("started");
            Object handle = payload.get("handle_id");
            assertThat(handle).isNotNull();
            assertThat(String.valueOf(handle)).startsWith("bg-");

            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(registry.completedOutcome(String.valueOf(handle))).isPresent();
        }
    }

    @Test
    void toolCardExposesStableIdentity() {
        try (AsyncProcessRegistry registry = new AsyncProcessRegistry()) {
            AsyncExecTool tool = new AsyncExecTool(registry);

            assertThat(tool.getCard().getId()).isEqualTo(AsyncExecTool.TOOL_ID);
            assertThat(tool.getCard().getName()).isEqualTo(AsyncExecTool.TOOL_NAME);
        }
    }

    private static List<String> javaVersionCommand() {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return List.of(java, "-version");
    }
}
