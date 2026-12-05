/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.superagent.master;

import com.openjiuwen.harness.superagent.api.DispatchDecision;
import com.openjiuwen.harness.superagent.api.ProgressContract;
import com.openjiuwen.harness.superagent.api.WorkerKind;
import com.openjiuwen.harness.superagent.api.WorkerSpec;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Stable wire format for master decisions.
 *
 * <p>Decisions are persisted and replayed, so their field names and enum values
 * are a public contract. Decoding is strict: unknown types and missing required
 * fields fail instead of producing a silently different decision.</p>
 *
 * @since 0.1.17
 */
public final class DispatchDecisionCodec {
    private static final String TYPE = "type";
    private static final String REASON = "reason";

    private DispatchDecisionCodec() {
    }

    /**
     * Encode a decision.
     *
     * @param decision decision
     * @return JSON-friendly map
     */
    public static Map<String, Object> encode(DispatchDecision decision) {
        if (decision instanceof DispatchDecision.DispatchTask task) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(TYPE, "DISPATCH_TASK");
            data.put("title", task.title());
            data.put("worker", encodeWorker(task.spec()));
            data.put("contract", encodeContract(task.contract()));
            return data;
        }
        if (decision instanceof DispatchDecision.ReplyUser reply) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(TYPE, "REPLY_USER");
            data.put("text", reply.text());
            data.put("target_id", reply.targetId());
            data.put("final", reply.isFinalReply());
            data.put(REASON, reply.reason());
            return data;
        }
        if (decision instanceof DispatchDecision.AskUser ask) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(TYPE, "ASK_USER");
            data.put("question", ask.question());
            data.put("options", ask.options());
            data.put(REASON, ask.reason());
            return data;
        }
        if (decision instanceof DispatchDecision.CancelWorker cancel) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(TYPE, "CANCEL_WORKER");
            data.put("worker_id", cancel.workerId());
            data.put(REASON, cancel.reason());
            return data;
        }
        if (decision instanceof DispatchDecision.Defer defer) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(TYPE, "DEFER");
            data.put(REASON, defer.reason());
            return data;
        }
        if (decision instanceof DispatchDecision.Noop noop) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(TYPE, "NOOP");
            data.put(REASON, noop.reason());
            return data;
        }
        throw new IllegalArgumentException("unsupported decision type " + decision.getClass().getName());
    }

    /**
     * Decode a decision.
     *
     * @param data encoded decision
     * @return decision
     */
    public static DispatchDecision decode(Map<String, Object> data) {
        if (data == null) {
            throw new IllegalArgumentException("decision must not be null");
        }
        String type = requiredText(data, TYPE).toUpperCase(Locale.ROOT);
        return switch (type) {
            case "DISPATCH_TASK" -> new DispatchDecision.DispatchTask(
                    requiredText(data, "title"),
                    decodeWorker(object(data, "worker")),
                    decodeContract(object(data, "contract")));
            case "REPLY_USER" -> new DispatchDecision.ReplyUser(
                    requiredText(data, "text"),
                    optionalText(data, "target_id").orElse(null),
                    Boolean.parseBoolean(String.valueOf(data.get("final"))),
                    optionalText(data, REASON).orElse(null));
            case "ASK_USER" -> new DispatchDecision.AskUser(
                    requiredText(data, "question"),
                    strings(data.get("options")),
                    optionalText(data, REASON).orElse(null));
            case "CANCEL_WORKER" -> new DispatchDecision.CancelWorker(
                    requiredText(data, "worker_id"),
                    optionalText(data, REASON).orElse(null));
            case "DEFER" -> new DispatchDecision.Defer(optionalText(data, REASON).orElse(null));
            case "NOOP" -> new DispatchDecision.Noop(optionalText(data, REASON).orElse(null));
            default -> throw new IllegalArgumentException("unknown decision type: " + type);
        };
    }

    private static Map<String, Object> encodeWorker(WorkerSpec spec) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("worker_id", spec.workerId());
        data.put("kind", spec.kind().name());
        data.put("title", spec.title());
        data.put("workspace", spec.workspace().toString());
        data.put("initial_task", spec.initialTask());
        data.put("allowed_tools", spec.allowedTools());
        data.put("mode_profile", spec.modeProfile());
        data.put("model_profile", spec.modelProfile());
        data.put("metadata", spec.metadata());
        return data;
    }

    private static WorkerSpec decodeWorker(Map<String, Object> data) {
        if (data == null) {
            throw new IllegalArgumentException("worker must not be null");
        }
        Object metadata = data.get("metadata");
        return new WorkerSpec(
                requiredText(data, "worker_id"),
                kind(data.get("kind")),
                requiredText(data, "title"),
                Path.of(requiredText(data, "workspace")),
                requiredText(data, "initial_task"),
                strings(data.get("allowed_tools")),
                optionalText(data, "mode_profile").orElse(null),
                optionalText(data, "model_profile").orElse(null),
                map(metadata));
    }

    private static Map<String, Object> encodeContract(ProgressContract contract) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("task_id", contract.taskId());
        List<Map<String, Object>> milestones = new ArrayList<>();
        for (ProgressContract.Milestone milestone : contract.milestones()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", milestone.name());
            item.put("done_when", milestone.doneWhen());
            milestones.add(item);
        }
        data.put("milestones", milestones);
        data.put("deadline_seconds", contract.deadline().toSeconds());
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("paths", contract.allowedScope().allowedPaths());
        scope.put("commands", contract.allowedScope().allowedCommands());
        scope.put("network", contract.allowedScope().networkAllow());
        data.put("scope", scope);
        data.put("max_reversibility", contract.maxReversibility().name());
        data.put("acceptance", contract.acceptanceCriteria());
        return data;
    }

    private static ProgressContract decodeContract(Map<String, Object> data) {
        if (data == null) {
            throw new IllegalArgumentException("contract must not be null");
        }
        List<ProgressContract.Milestone> milestones = new ArrayList<>();
        Object rawMilestones = data.get("milestones");
        if (rawMilestones instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) {
                    throw new IllegalArgumentException("milestone must be an object");
                }
                Map<String, Object> value = stringKeyed(map);
                milestones.add(new ProgressContract.Milestone(
                        requiredText(value, "name"), optionalText(value, "done_when").orElse(null)));
            }
        }
        ProgressContract.ActionScope scope = ProgressContract.ActionScope.empty();
        Object rawScope = data.get("scope");
        if (rawScope instanceof Map<?, ?> map) {
            Map<String, Object> value = stringKeyed(map);
            scope = new ProgressContract.ActionScope(
                    strings(value.get("paths")), strings(value.get("commands")), strings(value.get("network")));
        }
        return new ProgressContract(
                requiredText(data, "task_id"),
                milestones,
                Duration.ofSeconds(number(data.get("deadline_seconds"), 600L)),
                scope,
                reversibility(data.get("max_reversibility")),
                optionalText(data, "acceptance").orElse(null));
    }

    private static WorkerKind kind(Object value) {
        String text = value == null ? "" : String.valueOf(value).strip();
        if (text.isEmpty()) {
            return WorkerKind.SOLO_AGENT;
        }
        try {
            return WorkerKind.valueOf(text.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("unknown worker kind: " + text, error);
        }
    }

    private static ProgressContract.Reversibility reversibility(Object value) {
        String text = value == null ? "" : String.valueOf(value).strip();
        if (text.isEmpty()) {
            return ProgressContract.Reversibility.LOCAL_UNCOMMITTED;
        }
        try {
            return ProgressContract.Reversibility.valueOf(text.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("unknown reversibility: " + text, error);
        }
    }

    private static Map<String, Object> object(Map<String, Object> data, String key) {
        Object value = data.get(key);
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(key + " must not be null");
        }
        return stringKeyed(map);
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        return stringKeyed(map);
    }

    private static Map<String, Object> stringKeyed(Map<?, ?> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return out;
    }

    private static String requiredText(Map<String, Object> data, String key) {
        return optionalText(data, key).orElseThrow(
                () -> new IllegalArgumentException(key + " must not be blank"));
    }

    private static Optional<String> optionalText(Map<String, Object> data, String key) {
        Object value = data.get(key);
        if (value == null) {
            return Optional.empty();
        }
        String text = String.valueOf(value);
        return text.isBlank() ? Optional.empty() : Optional.of(text);
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            out.add(String.valueOf(item));
        }
        return out;
    }

    private static long number(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text) {
            try {
                return Long.parseLong(text.strip());
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException("invalid number: " + text, error);
            }
        }
        return fallback;
    }
}
