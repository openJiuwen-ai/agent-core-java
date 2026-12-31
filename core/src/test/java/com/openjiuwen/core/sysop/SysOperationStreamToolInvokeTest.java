/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.sysop;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdStreamResult;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;
import com.openjiuwen.core.sysop.result.ReadFileResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Stream sys-operation tools must return a complete invoke result while
 * {@code stream()} still yields incremental chunks.
 */
class SysOperationStreamToolInvokeTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void initCwd() {
        Cwd.initCwd(tempDir.toString(), tempDir.toString(), tempDir.toString(), null);
    }

    @AfterEach
    void clearCwd() {
        Cwd.clear();
    }

    @Test
    void executeCmdStreamInvokeReturnsCompleteOutput() throws Exception {
        SysOperationToolAdapter.ToolBinding tool = streamTool("shell", "execute_cmd_stream");

        Object result = tool.localFunction().invoke(Map.of(
                "command", echoCommand(),
                "cwd", tempDir.toString(),
                "timeout", 10
        ));

        assertThat(result).isInstanceOf(ExecuteCmdResult.class);
        ExecuteCmdResult cmdResult = (ExecuteCmdResult) result;
        assertThat(cmdResult.getCode())
                .as(cmdResult.getMessage())
                .isZero();
        assertThat(cmdResult.getData().getStdout()).contains("stream-ok");
        assertThat(cmdResult.getData().getExitCode()).isZero();
    }

    @Test
    void executeCmdStreamStillYieldsChunks() throws Exception {
        SysOperationToolAdapter.ToolBinding tool = streamTool("shell", "execute_cmd_stream");

        Iterator<Object> chunks = tool.localFunction().stream(Map.of(
                "command", echoCommand(),
                "cwd", tempDir.toString(),
                "timeout", 10
        ));
        List<ExecuteCmdStreamResult> results = new ArrayList<>();
        while (chunks.hasNext()) {
            results.add((ExecuteCmdStreamResult) chunks.next());
        }

        assertThat(results).isNotEmpty();
        assertThat(results.stream()
                .map(ExecuteCmdStreamResult::getData)
                .filter(data -> data != null && "stdout".equals(data.getType()))
                .map(data -> data.getText() == null ? "" : data.getText())
                .reduce("", String::concat)).contains("stream-ok");
        assertThat(results.get(results.size() - 1).getData().getExitCode()).isZero();
    }

    @Test
    void executeCodeStreamInvokeReturnsCompleteOutput() throws Exception {
        SysOperationToolAdapter.ToolBinding tool = streamTool("code", "execute_code_stream");

        Object result = tool.localFunction().invoke(Map.of(
                "code", "print('code-stream-ok')",
                "language", "python",
                "timeout", 10
        ));

        assertThat(result).isInstanceOf(ExecuteCodeResult.class);
        ExecuteCodeResult codeResult = (ExecuteCodeResult) result;
        assertThat(codeResult.getCode()).isZero();
        assertThat(codeResult.getData().getStdout()).contains("code-stream-ok");
    }

    @Test
    void readFileStreamInvokeReturnsCompleteContent() throws Exception {
        Path file = tempDir.resolve("stream-read.txt");
        Files.writeString(file, "alpha\nbeta\n", StandardCharsets.UTF_8);
        SysOperationToolAdapter.ToolBinding tool = streamTool("fs", "read_file_stream");

        Object result = tool.localFunction().invoke(Map.of(
                "path", "stream-read.txt",
                "mode", "text"
        ));

        assertThat(result).isInstanceOf(ReadFileResult.class);
        ReadFileResult readResult = (ReadFileResult) result;
        assertThat(readResult.getCode()).isZero();
        assertThat(String.valueOf(readResult.getData().getContent())).contains("alpha").contains("beta");
    }

    private SysOperationToolAdapter.ToolBinding streamTool(String opType, String toolName) {
        SysOperationCard card = new SysOperationCard(
                "stream-tool-invoke",
                OperationMode.LOCAL,
                LocalWorkConfig.builder().workDir(tempDir.toString()).build());
        SysOperation operation = new SysOperation(card);
        return SysOperationToolAdapter.extractTools(card, operation).stream()
                .filter(binding -> toolName.equals(binding.localFunction().getCard().getName()))
                .filter(binding -> binding.toolId().contains("." + opType + "."))
                .findFirst()
                .orElseThrow();
    }

    private static String echoCommand() {
        return "echo stream-ok";
    }
}
