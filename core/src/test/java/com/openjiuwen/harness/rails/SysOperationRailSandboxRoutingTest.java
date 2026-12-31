/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails;

import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.sysop.BaseFsOperation;
import com.openjiuwen.core.sysop.BaseShellOperation;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.result.ExecuteCmdData;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.FileSystemData;
import com.openjiuwen.core.sysop.result.FileSystemItem;
import com.openjiuwen.core.sysop.result.ListDirsResult;
import com.openjiuwen.core.sysop.result.ListFilesResult;
import com.openjiuwen.core.sysop.result.ReadFileData;
import com.openjiuwen.core.sysop.result.ReadFileResult;
import com.openjiuwen.core.sysop.result.SearchFilesData;
import com.openjiuwen.core.sysop.result.SearchFilesResult;
import com.openjiuwen.core.sysop.result.WriteFileData;
import com.openjiuwen.core.sysop.result.WriteFileResult;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.DeepAgentConfig;
import com.openjiuwen.harness.tools.ToolOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;

/**
 * Sandbox mode must keep builtin command and file tools off the host.
 */
class SysOperationRailSandboxRoutingTest {

    @TempDir
    private Path workspace;

    @Test
    void sandboxModeWriteFileDoesNotTouchHost() throws Exception {
        Files.writeString(workspace.resolve("host.txt"), "host-original", StandardCharsets.UTF_8);
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubWriteSuccess();

        withSandboxRail(sandbox.operation, agent -> {
            ToolOutput output = invoke(tool(agent, "write_file"), Map.of(
                    "file_path", "host.txt",
                    "content", "sandbox-write"));

            assertThat(output.isSuccess()).isTrue();
            assertThat(Files.readString(workspace.resolve("host.txt"), StandardCharsets.UTF_8))
                    .isEqualTo("host-original");
            Mockito.verify(sandbox.fs).writeFile(eq("host.txt"), eq("sandbox-write"), any(),
                    anyBoolean(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any(), any());
        });
    }

    @Test
    void sandboxModeEditFileDoesNotTouchHost() throws Exception {
        Files.writeString(workspace.resolve("edit.txt"), "alpha", StandardCharsets.UTF_8);
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubReadText("edit.txt", "sandbox-alpha");
        sandbox.stubWriteSuccess();

        withSandboxRail(sandbox.operation, agent -> {
            ToolOutput output = invoke(tool(agent, "edit_file"), Map.of(
                    "file_path", "edit.txt",
                    "old_string", "sandbox-alpha",
                    "new_string", "sandbox-beta"));

            assertThat(output.isSuccess()).isTrue();
            assertThat(Files.readString(workspace.resolve("edit.txt"), StandardCharsets.UTF_8))
                    .isEqualTo("alpha");
            Mockito.verify(sandbox.fs).writeFile(eq("edit.txt"), eq("sandbox-beta"), any(),
                    anyBoolean(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any(), any());
        });
    }

    @Test
    void sandboxModeReadFileDoesNotReadHost() throws Exception {
        Files.writeString(workspace.resolve("secret.txt"), "host-secret", StandardCharsets.UTF_8);
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubReadText("secret.txt", "sandbox-secret");

        withSandboxRail(sandbox.operation, agent -> {
            ToolOutput output = invoke(tool(agent, "read_file"), Map.of("file_path", "secret.txt"));

            assertThat(output.isSuccess()).isTrue();
            assertThat(data(output).get("content")).isEqualTo("sandbox-secret");
            Mockito.verify(sandbox.fs).readFile(eq("secret.txt"), any(), any(), any(), any(), any(),
                    anyInt(), any());
        });
    }

    @Test
    void sandboxModeGlobDoesNotWalkHost() throws Exception {
        Files.writeString(workspace.resolve("host-only.py"), "print(1)", StandardCharsets.UTF_8);
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubSearch("*.py", "sandbox.py");

        withSandboxRail(sandbox.operation, agent -> {
            ToolOutput output = invoke(tool(agent, "glob"), Map.of("pattern", "*.py"));

            assertThat(output.isSuccess()).isTrue();
            assertThat((List<String>) data(output).get("matches")).containsExactly("sandbox.py");
            Mockito.verify(sandbox.fs).searchFiles(anyString(), eq("*.py"), any());
        });
    }

    @Test
    void sandboxModeListFilesDoesNotListHost() throws Exception {
        Files.writeString(workspace.resolve("host-only.txt"), "host", StandardCharsets.UTF_8);
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubList("sandbox.txt", "sandbox-dir");

        withSandboxRail(sandbox.operation, agent -> {
            ToolOutput output = invoke(tool(agent, "list_files"), Map.of("path", ""));

            assertThat(output.isSuccess()).isTrue();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> entries = (List<Map<String, Object>>) data(output).get("entries");
            assertThat(entries).extracting(entry -> entry.get("name"))
                    .containsExactlyInAnyOrder("sandbox.txt", "sandbox-dir");
            Mockito.verify(sandbox.fs).listFiles(anyString(), anyBoolean(), any(), any(),
                    anyBoolean(), any(), any());
        });
    }

    @Test
    void sandboxModeGrepDoesNotScanHost() throws Exception {
        Files.writeString(workspace.resolve("host-grep.txt"), "needle-on-host", StandardCharsets.UTF_8);
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubRecursiveFiles("sandbox-grep.txt");
        sandbox.stubReadText("sandbox-grep.txt", "needle-in-sandbox");

        withSandboxRail(sandbox.operation, agent -> {
            ToolOutput output = invoke(tool(agent, "grep"), Map.of("pattern", "needle"));

            assertThat(output.isSuccess()).isTrue();
            assertThat((List<String>) data(output).get("matches")).containsExactly("sandbox-grep.txt");
            Mockito.verify(sandbox.fs).listFiles(anyString(), eq(true), any(), any(),
                    anyBoolean(), any(), any());
        });
    }

    @Test
    void sandboxGrepSkipsUnreadableFileAndKeepsMatches() throws Exception {
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubRecursiveFiles("missing.txt", "sandbox-grep.txt");
        sandbox.stubReadFailure("missing.txt", StatusCode.SYS_OPERATION_FS_EXECUTION_ERROR.code(),
                "file system operation execution error, execution: read_file, reason: File not found: missing.txt");
        sandbox.stubReadText("sandbox-grep.txt", "needle-in-sandbox");

        withSandboxRail(sandbox.operation, agent -> {
            ToolOutput output = invoke(tool(agent, "grep"), Map.of("pattern", "needle"));

            assertThat(output.isSuccess()).isTrue();
            assertThat((List<String>) data(output).get("matches")).containsExactly("sandbox-grep.txt");
        });
    }

    @Test
    void sandboxGrepSkipsMissingFileWhoseNameContainsTimeout() throws Exception {
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubRecursiveFiles("timeout.txt", "sandbox-grep.txt");
        sandbox.stubReadFailure("timeout.txt", StatusCode.SYS_OPERATION_FS_EXECUTION_ERROR.code(),
                "file system operation execution error, execution: read_file, reason: File not found: timeout.txt");
        sandbox.stubReadText("sandbox-grep.txt", "needle-in-sandbox");

        withSandboxRail(sandbox.operation, agent -> {
            ToolOutput output = invoke(tool(agent, "grep"), Map.of("pattern", "needle"));

            assertThat(output.isSuccess()).isTrue();
            assertThat((List<String>) data(output).get("matches")).containsExactly("sandbox-grep.txt");
        });
    }

    @Test
    void sandboxGrepServiceFailureIsNotReportedAsNoMatch() throws Exception {
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubRecursiveFiles("sandbox-grep.txt");
        sandbox.stubReadFailure("sandbox-grep.txt", StatusCode.SYS_OPERATION_FS_EXECUTION_ERROR.code(),
                "file system operation execution error, execution: read_file, reason: sandbox service connection failed");

        withSandboxRail(sandbox.operation, agent -> {
            ToolOutput output = invoke(tool(agent, "grep"), Map.of("pattern", "needle"));

            assertThat(output.isSuccess()).isFalse();
            assertThat(output.getError()).contains("sandbox service connection failed");
        });
    }

    @Test
    void sandboxModeBashDoesNotRunOnHost() throws Exception {
        Path marker = workspace.resolve("bash-host.txt");
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubShellSuccess("sandbox-bash");

        withSandboxRail(sandbox.operation, agent -> {
            String command = isWindows()
                    ? "echo leaked> \"" + marker + "\""
                    : "echo leaked > \"" + marker + "\"";
            ToolOutput output = invoke(tool(agent, "bash"), Map.of(
                    "command", command,
                    "workdir", workspace.toString()));

            assertThat(output.isSuccess()).isTrue();
            assertThat(Files.exists(marker)).isFalse();
            Mockito.verify(sandbox.shell).executeCmd(eq(command), any(), any(), any(), any(), any());
        });
    }

    @Test
    void sandboxModePowerShellDoesNotRunOnHost() throws Exception {
        if (!isWindows()) {
            return;
        }
        Path marker = workspace.resolve("ps-host.txt");
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubShellSuccess("sandbox-ps");

        withSandboxRail(sandbox.operation, agent -> {
            String command = "Set-Content -LiteralPath '" + marker + "' -Value leaked";
            ToolOutput output = invoke(tool(agent, "powershell"), Map.of("command", command));

            assertThat(output.isSuccess()).isTrue();
            assertThat(Files.exists(marker)).isFalse();
            Mockito.verify(sandbox.shell).executeCmd(eq(command), isNull(), any(), any(), any(),
                    eq(BaseShellOperation.ShellType.POWERSHELL));
        });
    }

    @Test
    void sandboxWriteFailureDoesNotFallBackToHost() throws Exception {
        Path hostFile = workspace.resolve("no-fallback.txt");
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubWriteFailure("sandbox unavailable");

        withSandboxRail(sandbox.operation, agent -> {
            ToolOutput output = invoke(tool(agent, "write_file"), Map.of(
                    "file_path", "no-fallback.txt",
                    "content", "should-not-land"));

            assertThat(output.isSuccess()).isFalse();
            assertThat(output.getError()).contains("sandbox unavailable");
            assertThat(Files.exists(hostFile)).isFalse();
        });
    }

    @Test
    void sandboxEditWriteFailureDoesNotReportSuccess() throws Exception {
        Files.writeString(workspace.resolve("edit-fail.txt"), "host-original", StandardCharsets.UTF_8);
        SandboxDouble sandbox = SandboxDouble.create();
        sandbox.stubReadText("edit-fail.txt", "sandbox-alpha");
        sandbox.stubWriteFailure("permission denied");

        withSandboxRail(sandbox.operation, agent -> {
            ToolOutput output = invoke(tool(agent, "edit_file"), Map.of(
                    "file_path", "edit-fail.txt",
                    "old_string", "sandbox-alpha",
                    "new_string", "sandbox-beta"));

            assertThat(output.isSuccess()).isFalse();
            assertThat(output.getError()).contains("permission denied");
            assertThat(Files.readString(workspace.resolve("edit-fail.txt"), StandardCharsets.UTF_8))
                    .isEqualTo("host-original");
        });
    }

    @Test
    void localModeWriteFileStillUsesHostWorkspace() throws Exception {
        withLocalRail(agent -> {
            ToolOutput output = invoke(tool(agent, "write_file"), Map.of(
                    "file_path", "local.txt",
                    "content", "local-ok"));

            assertThat(output.isSuccess()).isTrue();
            assertThat(Files.readString(workspace.resolve("local.txt"), StandardCharsets.UTF_8))
                    .isEqualTo("local-ok");
        });
    }

    @Test
    void localModeBashWithoutWorkdirRunsInTheWorkspace() throws Exception {
        // The tool body runs on a worker thread whose current directory is not the workspace. The rail hands
        // the workspace to the tool, so a command that names no directory still runs where the agent works.
        withLocalRail(agent -> {
            String name = "bash-local.txt";
            String command = isWindows()
                    ? "echo local> \"" + name + "\""
                    : "echo local > \"" + name + "\"";
            ToolOutput output = invoke(tool(agent, "bash"), Map.of("command", command));

            assertThat(output.isSuccess()).as(output.getError()).isTrue();
            assertThat(Files.exists(workspace.resolve(name))).isTrue();
        });
    }

    private void withSandboxRail(SysOperation sandbox, RailAssertion assertion) throws Exception {
        withRail(sandbox, assertion);
    }

    private void withLocalRail(RailAssertion assertion) throws Exception {
        withRail(null, assertion);
    }

    private void withRail(SysOperation sysOperation, RailAssertion assertion) throws Exception {
        Runner.start().toCompletableFuture().join();
        SysOperationRail rail = new SysOperationRail();
        DeepAgent agent = new DeepAgent(new AgentCard("sandbox-route-agent", "sandbox-route-agent", "test"));
        DeepAgentConfig config = new DeepAgentConfig();
        config.setLanguage("en");
        config.setWorkspace(workspace.toString());
        if (sysOperation != null) {
            config.setSysOperation(sysOperation);
            rail.setSysOperation(sysOperation);
        }
        agent.configure(config);
        try {
            rail.init(agent);
            assertion.verify(agent);
        } finally {
            rail.uninit(agent);
            Runner.stop().toCompletableFuture().join();
        }
    }

    private static Tool tool(DeepAgent agent, String name) {
        return agent.getAbilityManager().getTools().values().stream()
                .filter(card -> name.equals(card.getName()))
                .findFirst()
                .map(card -> (Tool) Runner.resourceMgr().getTool(card.getId()))
                .orElseThrow(() -> new AssertionError("missing tool " + name));
    }

    private static ToolOutput invoke(Tool tool, Map<String, Object> inputs) throws Exception {
        return (ToolOutput) tool.invoke(inputs, Map.of());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(ToolOutput output) {
        return (Map<String, Object>) output.getData();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    @FunctionalInterface
    private interface RailAssertion {
        void verify(DeepAgent agent) throws Exception;
    }

    private static final class SandboxDouble {
        private final SysOperation operation = Mockito.mock(SysOperation.class);
        private final BaseFsOperation fs = Mockito.mock(BaseFsOperation.class);
        private final BaseShellOperation shell = Mockito.mock(BaseShellOperation.class);

        static SandboxDouble create() {
            SandboxDouble sandbox = new SandboxDouble();
            Mockito.when(sandbox.operation.getMode()).thenReturn(OperationMode.SANDBOX);
            Mockito.when(sandbox.fs.getMode()).thenReturn(OperationMode.SANDBOX);
            Mockito.when(sandbox.shell.getMode()).thenReturn(OperationMode.SANDBOX);
            Mockito.when(sandbox.operation.fs()).thenReturn(sandbox.fs);
            Mockito.when(sandbox.operation.shell()).thenReturn(sandbox.shell);
            Mockito.when(sandbox.operation.getOperation("fs")).thenReturn(sandbox.fs);
            Mockito.when(sandbox.operation.getOperation("shell")).thenReturn(sandbox.shell);
            return sandbox;
        }

        void stubWriteSuccess() {
            Mockito.when(fs.writeFile(anyString(), anyString(), any(), anyBoolean(), anyBoolean(),
                            anyBoolean(), anyBoolean(), any(), any(), any()))
                    .thenAnswer(call -> CompletableFuture.completedFuture(new WriteFileResult(0, "",
                            WriteFileData.builder()
                                    .path(call.getArgument(0))
                                    .size(String.valueOf((Object) call.getArgument(1)).length())
                                    .mode("text")
                                    .build())));
        }

        void stubWriteFailure(String message) {
            Mockito.when(fs.writeFile(anyString(), anyString(), any(), anyBoolean(), anyBoolean(),
                            anyBoolean(), anyBoolean(), any(), any(), any()))
                    .thenReturn(CompletableFuture.completedFuture(new WriteFileResult(-1, message, null)));
        }

        void stubReadText(String path, String content) {
            ReadFileResult result = new ReadFileResult();
            result.setCode(0);
            result.setMessage("");
            result.setData(ReadFileData.builder().path(path).content(content).mode("text").build());
            Mockito.when(fs.readFile(eq(path), any(), any(), any(), any(), any(), anyInt(), any()))
                    .thenReturn(CompletableFuture.completedFuture(result));
        }

        void stubReadFailure(String path, int code, String message) {
            ReadFileResult result = new ReadFileResult();
            result.setCode(code);
            result.setMessage(message);
            result.setData(null);
            Mockito.when(fs.readFile(eq(path), any(), any(), any(), any(), any(), anyInt(), any()))
                    .thenReturn(CompletableFuture.completedFuture(result));
        }

        void stubSearch(String pattern, String match) {
            Mockito.when(fs.searchFiles(anyString(), eq(pattern), any()))
                    .thenReturn(CompletableFuture.completedFuture(new SearchFilesResult(0, "",
                            SearchFilesData.builder()
                                    .matchingFiles(List.of(FileSystemItem.builder()
                                            .name(match)
                                            .path(match)
                                            .build()))
                                    .totalMatches(1)
                                    .searchPattern(pattern)
                                    .build())));
        }

        void stubList(String fileName, String dirName) {
            Mockito.when(fs.listFiles(anyString(), anyBoolean(), any(), any(), anyBoolean(), any(), any()))
                    .thenReturn(CompletableFuture.completedFuture(new ListFilesResult(0, "",
                            FileSystemData.builder()
                                    .listItems(List.of(FileSystemItem.builder()
                                            .name(fileName)
                                            .path(fileName)
                                            .isDirectory(false)
                                            .build()))
                                    .totalCount(1)
                                    .build())));
            Mockito.when(fs.listDirectories(anyString(), anyBoolean(), any(), any(), anyBoolean(), any()))
                    .thenReturn(CompletableFuture.completedFuture(new ListDirsResult(0, "",
                            FileSystemData.builder()
                                    .listItems(List.of(FileSystemItem.builder()
                                            .name(dirName)
                                            .path(dirName)
                                            .isDirectory(true)
                                            .build()))
                                    .totalCount(1)
                                    .build())));
        }

        void stubRecursiveFiles(String... fileNames) {
            List<FileSystemItem> items = new ArrayList<>();
            for (String fileName : fileNames) {
                items.add(FileSystemItem.builder()
                        .name(fileName)
                        .path(fileName)
                        .isDirectory(false)
                        .build());
            }
            Mockito.when(fs.listFiles(anyString(), eq(true), any(), any(), anyBoolean(), any(), any()))
                    .thenReturn(CompletableFuture.completedFuture(new ListFilesResult(0, "",
                            FileSystemData.builder()
                                    .listItems(items)
                                    .totalCount(items.size())
                                    .build())));
        }

        void stubShellSuccess(String stdout) {
            ExecuteCmdResult result = new ExecuteCmdResult(0, "", ExecuteCmdData.builder()
                    .stdout(stdout)
                    .stderr("")
                    .exitCode(0)
                    .build());
            Mockito.when(shell.executeCmd(anyString(), any(), any(), any(), any(), any()))
                    .thenReturn(CompletableFuture.completedFuture(result));
        }
    }
}
