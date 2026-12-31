/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.master;

import com.openjiuwen.harness.superagent.api.DispatchResult;
import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.api.WorkerKind;
import com.openjiuwen.harness.superagent.api.WorkerSnapshot;
import com.openjiuwen.harness.superagent.api.WorkerSpec;
import com.openjiuwen.harness.superagent.tools.ToolSchemas;
import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.harness.tools.ToolOutput;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Control tools exposed to the master.
 *
 * <p>This list is a whitelist: the master receives these tools and no
 * shell or filesystem tools, so it cannot execute work itself.</p>
 *
 * @since 0.1.17
 */
public final class MasterTools {
    /** Tool id: dispatch a task to a new worker. */
    public static final String DISPATCH_TASK = "dispatch_task";

    /** Tool id: reply to the user without dispatching. */
    public static final String REPLY_USER = "reply_user";

    /** Tool id: ask the user a question and end the turn. */
    public static final String ASK_USER = "ask_user";

    /** Tool id: cancel a running worker. */
    public static final String CANCEL_WORKER = "cancel_worker";

    /** Tool id: list workers with their current state. */
    public static final String LIST_WORKERS = "list_workers";

    /** Tool id: deliver project files as downloadable attachments. */
    public static final String SEND_FILE_TO_USER = "send_file_to_user";

    private MasterTools() {
    }

    /**
     * Build the control tool set.
     *
     * @param sink executor of the requested actions
     * @return tools wired to {@code sink}
     */
    public static List<Tool> create(MasterControlSink sink) {
        List<Tool> tools = new ArrayList<>();
        tools.add(dispatchTool(sink));
        tools.add(replyTool(sink));
        tools.add(askTool(sink));
        tools.add(sendFileTool(sink));
        tools.add(cancelTool(sink));
        tools.add(listTool(sink));
        return tools;
    }

    private static Tool dispatchTool(MasterControlSink sink) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("title", ToolSchemas.field("string", "Short task title."));
        properties.put("worker_id", ToolSchemas.field("string", "Stable worker identifier."));
        properties.put("kind", ToolSchemas.field("string", "SOLO_AGENT or AGENT_TEAM."));
        properties.put("workspace", ToolSchemas.field("string", "Absolute workspace root."));
        properties.put("task", ToolSchemas.field("string", "Task brief handed to the worker."));
        properties.put("mode_profile", ToolSchemas.field("string", "Prompt/tool profile; optional."));
        properties.put("model_profile", ToolSchemas.field("string", "Model profile; optional."));
        properties.put("allowed_tools", ToolSchemas.arrayField("Tool ids the worker may use."));
        properties.put("write_paths", ToolSchemas.arrayField(
                "Files or directories this worker will modify. Omit for read-only tasks; "
                        + "only overlapping declarations block concurrent dispatch."));
        properties.put("task_id", ToolSchemas.field("string", "Task identifier for the contract."));
        properties.put("deadline_seconds", ToolSchemas.field("integer", "Deadline in seconds."));
        properties.put("acceptance", ToolSchemas.field("string", "Acceptance statement."));
        ToolCard card = card(DISPATCH_TASK,
                "Dispatch a task to a new worker. Returns ACCEPTED, QUEUED or REJECTED.");
        card.setInputParams(ToolSchemas.schema(properties,
                List.of("title", "worker_id", "workspace", "task", "task_id")));
        return new LocalFunction(card, inputs -> dispatch(sink, inputs));
    }

    private static Object dispatch(MasterControlSink sink, Map<String, Object> inputs) {
        try {
            String workspace = ToolSchemas.requireText(inputs, "workspace");
            List<String> writePaths = ToolSchemas.strings(inputs.get("write_paths"));
            Map<String, Object> metadata = writePaths.isEmpty()
                    ? Map.of()
                    : Map.of(WorkerSpec.WRITE_PATHS_METADATA_KEY, List.copyOf(writePaths));
            WorkerSpec spec = new WorkerSpec(
                    ToolSchemas.requireText(inputs, "worker_id"),
                    kind(inputs.get("kind")),
                    ToolSchemas.requireText(inputs, "title"),
                    Path.of(workspace),
                    ToolSchemas.requireText(inputs, "task"),
                    ToolSchemas.strings(inputs.get("allowed_tools")),
                    ToolSchemas.optionalText(inputs, "mode_profile").orElse(null),
                    ToolSchemas.optionalText(inputs, "model_profile").orElse(null),
                    metadata);
            ProgressContract contract = new ProgressContract(
                    ToolSchemas.requireText(inputs, "task_id"),
                    List.of(),
                    Duration.ofSeconds(ToolSchemas.number(inputs.get("deadline_seconds"), 600)),
                    new ProgressContract.ActionScope(List.of(workspace), List.of(), List.of()),
                    writePaths.isEmpty()
                            ? ProgressContract.Reversibility.READ_ONLY
                            : ProgressContract.Reversibility.LOCAL_UNCOMMITTED,
                    ToolSchemas.optionalText(inputs, "acceptance").orElse(null));
            DispatchResult result = sink.dispatch(
                    ToolSchemas.requireText(inputs, "title"), spec, contract);
            Loggers.AGENT.info("master tool dispatch_task: worker={}, status={}, reason={}",
                    result.workerId(), result.status(), result.reason());
            return ToolOutput.success(toMap(result));
        } catch (IllegalArgumentException error) {
            Loggers.AGENT.info("master tool dispatch_task rejected: {}", error.getMessage());
            return ToolOutput.failure("dispatch_task: " + error.getMessage());
        }
    }

    private static Tool replyTool(MasterControlSink sink) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("text", ToolSchemas.field("string", "Reply text for the user."));
        properties.put("final", ToolSchemas.field("boolean", "Whether this closes the turn."));
        ToolCard card = card(REPLY_USER, "Reply to the user.");
        card.setInputParams(ToolSchemas.schema(properties, List.of("text")));
        return new LocalFunction(card, inputs -> {
            String text = ToolSchemas.requireText(inputs, "text");
            boolean isFinalReply = Boolean.parseBoolean(String.valueOf(inputs.get("final")));
            Loggers.AGENT.info("master tool reply_user: final={}, chars={}", isFinalReply, text);
            sink.reply(text, isFinalReply);
            return ToolOutput.success(Map.of("status", "delivered"));
        });
    }

    private static Tool askTool(MasterControlSink sink) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("question", ToolSchemas.field("string", "Question for the user."));
        properties.put("options", ToolSchemas.arrayField("Answer options; optional."));
        ToolCard card = card(ASK_USER, "Ask the user a question and end the turn.");
        card.setInputParams(ToolSchemas.schema(properties, List.of("question")));
        return new LocalFunction(card, inputs -> {
            String question = ToolSchemas.requireText(inputs, "question");
            List<String> options = ToolSchemas.strings(inputs.get("options"));
            Loggers.AGENT.info("master tool ask_user: options={}", options.size());
            sink.ask(question, options);
            return ToolOutput.success(Map.of("status", "asked"));
        });
    }

    private static Tool sendFileTool(MasterControlSink sink) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("abs_file_path_list", ToolSchemas.field("string",
                "Absolute file path, or a JSON-encoded array of absolute file paths in the current project."));
        properties.put("target_channels", ToolSchemas.arrayField(
                "Omit to deliver to this WebUI conversation. Only web is supported."));
        ToolCard card = card(SEND_FILE_TO_USER,
                "Deliver existing project files as downloadable attachments in the current WebUI chat. "
                        + "Maximum 16 files, 4 MiB each. Does not send files to other users or external channels.");
        card.setInputParams(ToolSchemas.schema(properties, List.of("abs_file_path_list")));
        return new LocalFunction(card, inputs -> {
            Object raw = inputs.get("abs_file_path_list");
            List<String> paths = ToolSchemas.stringList(raw);
            Loggers.AGENT.info("master tool send_file_to_user: count={}", paths.size());
            return ToolOutput.success(sink.sendFile(paths));
        });
    }

    private static Tool cancelTool(MasterControlSink sink) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("worker_id", ToolSchemas.field("string", "Worker to cancel."));
        ToolCard card = card(CANCEL_WORKER, "Cancel a running worker.");
        card.setInputParams(ToolSchemas.schema(properties, List.of("worker_id")));
        return new LocalFunction(card, inputs -> {
            String workerId = ToolSchemas.requireText(inputs, "worker_id");
            boolean isCancelled = sink.cancel(workerId);
            Loggers.AGENT.info("master tool cancel_worker: worker={}, cancelled={}", workerId, isCancelled);
            return ToolOutput.success(Map.of("cancelled", isCancelled));
        });
    }

    private static Tool listTool(MasterControlSink sink) {
        ToolCard card = card(LIST_WORKERS, "List workers with their current state.");
        card.setInputParams(ToolSchemas.schema(Map.of(), List.of()));
        return new LocalFunction(card, inputs -> {
            List<Map<String, Object>> workers = new ArrayList<>();
            for (WorkerSnapshot snapshot : sink.workers()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("worker_id", snapshot.workerId());
                item.put("title", snapshot.title());
                item.put("state", snapshot.state().name());
                item.put("task_id", snapshot.taskId());
                workers.add(item);
            }
            Loggers.AGENT.info("master tool list_workers: count={}", workers.size());
            return ToolOutput.success(workers);
        });
    }

    private static Map<String, Object> toMap(DispatchResult result) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", result.status().name());
        data.put("reason", result.reason().name());
        if (result.workerId() != null) {
            data.put("worker_id", result.workerId());
        }
        if (result.detail() != null) {
            data.put("detail", result.detail());
        }
        return data;
    }

    private static ToolCard card(String id, String description) {
        return ToolCard.builder().id("superagent." + id).name(id).description(description).build();
    }

    private static WorkerKind kind(Object value) {
        String text = value == null ? "" : String.valueOf(value).strip();
        if (text.isEmpty()) {
            return WorkerKind.SOLO_AGENT;
        }
        return WorkerKind.valueOf(text.toUpperCase(java.util.Locale.ROOT));
    }
}
