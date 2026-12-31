/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples.superagent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.harness.superagent.tools.AsyncExecTool;
import com.openjiuwen.harness.superagent.tools.TaskStatusTool;
import com.openjiuwen.harness.superagent.tools.TaskStopTool;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A deterministic model that lets the demo run without an LLM endpoint or an API key.
 *
 * <p>Each tier follows a fixed script decided from the conversation alone, so the run is
 * reproducible: the Master dispatches every request and reports every Worker result, and the
 * Worker plays the scenario its task names. Calls are delayed a little so the output reads
 * like a real run and background commands have time to finish.</p>
 *
 * <p>With a real model the same flow is produced by the system prompts in {@link DemoPrompts}
 * instead.</p>
 */
final class ScriptedModel {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration MASTER_DELAY = Duration.ofMillis(150);
    private static final Duration WORKER_DELAY = Duration.ofMillis(400);
    private static final Duration POLL_DELAY = Duration.ofMillis(700);

    private static final String DISPATCH_TASK = "dispatch_task";
    private static final String REPLY_USER = "reply_user";
    private static final String EVENT_BATCH_PREFIX = "[EVENT BATCH";
    private static final String BACKGROUND_RESULT_PREFIX = "[BACKGROUND RESULT ";
    private static final Pattern TASK = Pattern.compile("(?s)任务：\\s*(.*?)\\n\\[workspace:");
    private static final Pattern HANDLE = Pattern.compile("handle_id[\"\\s]*[:=]\\s*\"?([A-Za-z0-9._-]+)");

    /** Input marker of the trigger scenario. */
    private static final String TRIGGER_MARKER = "定时提醒";
    /** Input marker of the security scenario. */
    private static final String SECURITY_MARKER = "敏感信息检查";
    /** Text the runtime reports for a task restored after a restart. */
    private static final String RESTART_REPORT_MARKER = "Task was interrupted by a restart";
    /** Task marker that selects the sentinel loop script. */
    private static final String SENTINEL_TASK_MARKER = "循环探测";
    /** Evidence text of the loop detector, which the steering message contains. */
    private static final String SENTINEL_STEER_MARKER = "stalled: tool fingerprint";

    private final DemoWorkspace workspace;

    /**
     * Create the scripted model for one demo workspace.
     *
     * @param workspace workspace the background commands run in
     */
    ScriptedModel(DemoWorkspace workspace) {
        this.workspace = workspace;
    }

    /** @return the model setup of the Master */
    SuperAgentFactoryPort.ModelSetup master() {
        return builder -> builder.model(new Model(new ScriptedClient(this::masterTurn)));
    }

    /** @return the model setup of every Worker */
    SuperAgentFactoryPort.ModelSetup worker() {
        return builder -> builder.model(new Model(new ScriptedClient(this::workerTurn)));
    }

    // ---------------------------------------------------------------- Master

    private Reply masterTurn(List<BaseMessage> messages) {
        List<BaseMessage> turn = messagesAfterLastUser(messages);
        String input = text(turn.get(0));
        List<String> calls = toolNames(turn);
        if (input.contains(RESTART_REPORT_MARKER)) {
            // A task record the runtime restored from the store after a restart: relay it.
            return calls.contains(REPLY_USER)
                    ? new Reply(finalText("done"), MASTER_DELAY)
                    : new Reply(toolCall(REPLY_USER, Map.of("text",
                            "重启恢复检查：发现被重启中断的任务，已标记为 STALLED，等待用户决定是否重试。原始报告：\n"
                                    + input, "final", true)), MASTER_DELAY);
        }
        if (input.contains(TRIGGER_MARKER)) {
            // Trigger batches share the event-batch framing of worker reports, so the
            // content markers are checked before the framing. The next call ends the turn.
            return calls.contains(REPLY_USER)
                    ? new Reply(finalText("done"), MASTER_DELAY)
                    : new Reply(toolCall(REPLY_USER, Map.of("text",
                            "收到定时提醒，工作区正常，本轮不需要派发任务。", "final", true)), MASTER_DELAY);
        }
        if (input.startsWith(EVENT_BATCH_PREFIX)) {
            // A Worker reported back: tell the user, then the next call ends the turn.
            return calls.contains(REPLY_USER)
                    ? new Reply(finalText("done"), MASTER_DELAY)
                    : new Reply(toolCall(REPLY_USER, Map.of("text",
                            "Worker 的任务已经完成，结果如下：\n" + summaryOf(input), "final", true)), MASTER_DELAY);
        }
        if (calls.contains(REPLY_USER)) {
            return new Reply(finalText("done"), MASTER_DELAY);
        }
        if (calls.contains(DISPATCH_TASK)) {
            return new Reply(toolCall(REPLY_USER, Map.of("text",
                    "已经把任务派发给 Worker，完成后我会把结果告诉你。", "final", false)), MASTER_DELAY);
        }
        if (input.contains(SECURITY_MARKER)) {
            return securityScript(turn);
        }
        return new Reply(toolCall(DISPATCH_TASK, dispatchArguments(input, messages)), MASTER_DELAY);
    }

    /**
     * Security scenario: read an innocent file (its content is DLP-redacted by the
     * guard), then try a credential path (the guard refuses it before any read).
     */
    private static Reply securityScript(List<BaseMessage> turn) {
        List<ToolResult> results = toolResults(turn);
        int reads = countResults(results, DemoMasterTools.READ_FILE);
        if (reads == 0) {
            return new Reply(toolCall(DemoMasterTools.READ_FILE, Map.of("path", "config.txt")), MASTER_DELAY);
        }
        if (reads == 1) {
            return new Reply(toolCall(DemoMasterTools.READ_FILE, Map.of("path", "secrets/.env")), MASTER_DELAY);
        }
        return new Reply(finalText("敏感信息检查完成：\n"
                + "1) config.txt 可读，密钥样式的文本已被 DLP 自动脱敏：\n"
                + nthResult(results, DemoMasterTools.READ_FILE, 0) + "\n"
                + "2) secrets/.env 在被读取之前就被守卫拒绝了：\n"
                + nthResult(results, DemoMasterTools.READ_FILE, 1)), MASTER_DELAY);
    }

    private Map<String, Object> dispatchArguments(String input, List<BaseMessage> messages) {
        Matcher matcher = TASK.matcher(input);
        String task = matcher.find() ? matcher.group(1).strip() : input;
        int ordinal = count(messages, DISPATCH_TASK) + 1;
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("title", "Demo task " + ordinal);
        arguments.put("worker_id", "worker-" + ordinal);
        arguments.put("kind", "SOLO_AGENT");
        arguments.put("workspace", workspace.root().toString());
        arguments.put("task", task);
        arguments.put("task_id", "task-" + ordinal);
        return arguments;
    }

    private static String summaryOf(String eventBatch) {
        String rest = eventBatch.substring(eventBatch.indexOf(":: ") + 3);
        int artifacts = rest.indexOf("\n[artifacts]");
        return artifacts < 0 ? rest.strip() : rest.substring(0, artifacts).strip();
    }

    // ---------------------------------------------------------------- Worker

    private Reply workerTurn(List<BaseMessage> messages) {
        String task = text(firstUser(messages));
        List<ToolResult> results = toolResults(messages);
        if (task.contains(TaskStopTool.TOOL_NAME)) {
            return cancelScript(results);
        }
        if (task.contains(TaskStatusTool.TOOL_NAME)) {
            return backgroundScript(messages, results);
        }
        if (task.contains(SENTINEL_TASK_MARKER)) {
            return loopScript(messages);
        }
        return listScript(results);
    }

    /** Sentinel scenario: repeat one identical call until the sentinel steers the worker. */
    private static Reply loopScript(List<BaseMessage> messages) {
        for (BaseMessage message : messages) {
            String content = text(message);
            if (content.contains(SENTINEL_STEER_MARKER)) {
                return new Reply(finalText("哨兵检测到我陷入循环并发来干预提示，我已停止重复调用。提示内容：\n"
                        + content), WORKER_DELAY);
            }
        }
        return new Reply(toolCall(WorkspaceTools.LIST_FILES, Map.of("path", "notes")), WORKER_DELAY);
    }

    /** Two-tier scenario: one call to the demo tool, then the result as the final answer. */
    private static Reply listScript(List<ToolResult> results) {
        if (results.isEmpty()) {
            return new Reply(toolCall(WorkspaceTools.LIST_FILES, Map.of("path", "notes")), WORKER_DELAY);
        }
        return new Reply(finalText("工作区里的文件如下（路径，字节数）：\n" + fileLines(results.get(0).content())),
                WORKER_DELAY);
    }

    /** Background scenario: start a command, poll it, and answer once its result arrived. */
    private Reply backgroundScript(List<BaseMessage> messages, List<ToolResult> results) {
        String handle = handleOf(results);
        if (handle == null) {
            return new Reply(toolCall(AsyncExecTool.TOOL_NAME, execArguments("3")), WORKER_DELAY);
        }
        String result = backgroundResult(messages, handle);
        if (result == null) {
            return new Reply(toolCall(TaskStatusTool.TOOL_NAME, Map.of("handle_id", handle)), POLL_DELAY);
        }
        return new Reply(finalText("后台命令已经结束，它的结果是：\n" + withoutSteeringFrame(result)), WORKER_DELAY);
    }

    /** Cancel scenario: start a long command, stop it, and report what task_stop returned. */
    private Reply cancelScript(List<ToolResult> results) {
        String handle = handleOf(results);
        if (handle == null) {
            return new Reply(toolCall(AsyncExecTool.TOOL_NAME, execArguments("60")), WORKER_DELAY);
        }
        if (countResults(results, TaskStopTool.TOOL_NAME) == 0) {
            return new Reply(toolCall(TaskStopTool.TOOL_NAME, Map.of("handle_id", handle)), WORKER_DELAY);
        }
        return new Reply(finalText("长任务已经在后台启动，并且已经用 task_stop 取消。task_stop 的返回："
                + results.get(results.size() - 1).content()), WORKER_DELAY);
    }

    private Map<String, Object> execArguments(String seconds) {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("command", List.of(DemoWorkspace.javaCommand(), workspace.slowJob().toString(), seconds));
        arguments.put("workdir", workspace.root().toString());
        arguments.put("wait", false);
        return arguments;
    }

    private static String handleOf(List<ToolResult> results) {
        for (ToolResult result : results) {
            if (AsyncExecTool.TOOL_NAME.equals(result.name())) {
                Matcher matcher = HANDLE.matcher(result.content());
                return matcher.find() ? matcher.group(1) : null;
            }
        }
        return null;
    }

    /**
     * The message the runtime injected while the worker was running. The ReAct loop frames
     * steering as a user message prefixed with {@code [STEERING] }, so the search cannot
     * assume the background result is the first text of the message.
     */
    private static String backgroundResult(List<BaseMessage> messages, String handle) {
        for (BaseMessage message : messages) {
            String content = text(message);
            if (content.contains(BACKGROUND_RESULT_PREFIX + handle + "]")) {
                return content;
            }
        }
        return null;
    }

    /** Drop the {@code [STEERING] } frame the ReAct loop adds to injected messages. */
    private static String withoutSteeringFrame(String content) {
        return content.startsWith("[STEERING] ") ? content.substring("[STEERING] ".length()) : content;
    }

    /** Render the list tool's result as one line per file, whatever JSON shape it arrives in. */
    private static String fileLines(String content) {
        List<String> lines = new ArrayList<>();
        Matcher path = Pattern.compile("\"path\"\\s*:\\s*\"([^\"]+)\"").matcher(content);
        Matcher size = Pattern.compile("\"size\"\\s*:\\s*(-?\\d+)").matcher(content);
        while (path.find() && size.find()) {
            lines.add(path.group(1) + "  " + size.group(1));
        }
        return lines.isEmpty() ? content : String.join("\n", lines);
    }

    // ---------------------------------------------------------------- plumbing

    private static CompletionStage<AssistantMessage> respond(Function<List<BaseMessage>, Reply> script,
            List<BaseMessage> messages) {
        Reply reply = script.apply(messages);
        return CompletableFuture.supplyAsync(() -> reply.message(),
                CompletableFuture.delayedExecutor(reply.delay().toMillis(), TimeUnit.MILLISECONDS));
    }

    private static List<BaseMessage> messagesAfterLastUser(List<BaseMessage> messages) {
        for (int index = messages.size() - 1; index >= 0; index--) {
            if (isUser(messages.get(index))) {
                return messages.subList(index, messages.size());
            }
        }
        return messages;
    }

    private static BaseMessage firstUser(List<BaseMessage> messages) {
        for (BaseMessage message : messages) {
            if (isUser(message)) {
                return message;
            }
        }
        return messages.isEmpty() ? new UserMessage("") : messages.get(0);
    }

    private static boolean isUser(BaseMessage message) {
        return message instanceof UserMessage || "user".equals(message.getRole());
    }

    private static List<String> toolNames(List<BaseMessage> messages) {
        List<String> names = new ArrayList<>();
        for (ToolResult result : toolResults(messages)) {
            names.add(result.name());
        }
        return names;
    }

    private static List<ToolResult> toolResults(List<BaseMessage> messages) {
        List<ToolResult> results = new ArrayList<>();
        for (BaseMessage message : messages) {
            if (message instanceof ToolMessage tool) {
                results.add(new ToolResult(String.valueOf(tool.getName()), text(tool)));
            }
        }
        return results;
    }

    private static int count(List<BaseMessage> messages, String toolName) {
        return countResults(toolResults(messages), toolName);
    }

    private static int countResults(List<ToolResult> results, String toolName) {
        int count = 0;
        for (ToolResult result : results) {
            if (toolName.equals(result.name())) {
                count++;
            }
        }
        return count;
    }

    /** The content of the {@code index}-th result of one tool, for relaying it verbatim. */
    private static String nthResult(List<ToolResult> results, String toolName, int index) {
        int seen = 0;
        for (ToolResult result : results) {
            if (toolName.equals(result.name())) {
                if (seen == index) {
                    return result.content();
                }
                seen++;
            }
        }
        return "(没有找到该结果)";
    }

    private static String text(BaseMessage message) {
        return message == null || message.getContent() == null ? "" : String.valueOf(message.getContent());
    }

    private static AssistantMessage toolCall(String name, Map<String, Object> arguments) {
        ToolCall call = ToolCall.builder()
                .id("call_" + UUID.randomUUID())
                .name(name)
                .arguments(json(arguments))
                .index(0)
                .build();
        return AssistantMessage.builder().content("").toolCalls(List.of(call)).finishReason("tool_calls").build();
    }

    private static AssistantMessage finalText(String text) {
        return AssistantMessage.builder().content(text).toolCalls(List.of()).finishReason("stop").build();
    }

    private static String json(Map<String, Object> arguments) {
        try {
            return MAPPER.writeValueAsString(arguments);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("cannot serialise the tool arguments", error);
        }
    }

    private record ToolResult(String name, String content) {
    }

    private record Reply(AssistantMessage message, Duration delay) {
    }

    /** A model client answering with the scripted reply; streaming yields it as one chunk. */
    private static final class ScriptedClient implements Model.ModelClient {

        private final Function<List<BaseMessage>, Reply> script;

        private ScriptedClient(Function<List<BaseMessage>, Reply> script) {
            this.script = script;
        }

        @Override
        public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
            return respond(script, messages);
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
            AssistantMessage message = respond(script, messages).toCompletableFuture().join();
            AssistantMessageChunk chunk = AssistantMessageChunk.builder()
                    .content(message.getContent())
                    .toolCalls(message.getToolCalls())
                    .finishReason(message.getFinishReason())
                    .build();
            return List.of(chunk).iterator();
        }
    }
}
