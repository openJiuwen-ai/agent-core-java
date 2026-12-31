/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.prompts.tools;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bilingual descriptions and input schemas of the runtime subagent tools.
 *
 * <p>Mirrors Python's {@code openjiuwen/harness/prompts/tools/subagent_tools.py}. The six tools are
 * the only providers this task registers; {@code task_tool} and {@code sessions_*} deliberately stay
 * unregistered so their existing declarations are untouched.</p>
 *
 * @since 0.1.19
 */
public final class SubagentToolsPromptToolProviders {

    private static final String DEFAULT_LANGUAGE = "cn";
    private static final String LANGUAGE_CN = "cn";

    private static final Map<String, String> SUBAGENT_SPAWN_DESCRIPTION = Map.of(
            "cn", "仅在用户或 AGENTS.md/技能明确要求委派时，为独立、可并行的任务启动常驻子代理。"
                    + "提供 display_name、role 和完整上下文。返回 subagent_id 和 task_id，"
                    + "同一 turn 用 subagent_wait 取结果。"
                    + "已有存活实例可继续派任务。浏览器操作走同步 task_tool。"
                    + "\n\n可用代理类型（仅供选择，不能单凭此列表派生）：\n{available_agents}",
            "en", "Start an authorized persistent independent task only when the user or AGENTS.md/skill"
                    + " explicitly requests delegation. Give display_name, role and full context."
                    + " Returns subagent_id/task_id. Wait in the same turn and follow up on live"
                    + " instances. Browser work uses synchronous task_tool."
                    + " Available agent types (selection, not authorization):\n{available_agents}"
    );

    private static final Map<String, String> SUBAGENT_WAIT_DESCRIPTION = Map.of(
            "cn", "等待指定子代理进入终态，返回状态、结果、完整回答文件路径和超时信息。"
                    + "用 output_files[id] 读取完整回答，避免要求子代理重复发送。遵循子代理生命周期规则。",
            "en", "Wait for all IDs: statuses/results/output_files/timed_out. Read output_files[id] for the"
                    + " full answer; do not ask the child to repeat. Follow lifecycle rules."
    );

    private static final Map<String, String> SUBAGENT_LIST_DESCRIPTION = Map.of(
            "cn", "查询当前可派发的子代理类型时，以本次返回的 available_types 为准，"
                    + "按 subagent_spawn 和 task_tool 分组。"
                    + "另列出容量、存活实例 live_subagents（别名 subagents）、"
                    + "已关闭实例 closed_subagents 及各自数量。"
                    + "向存活实例发任务，恢复已关闭实例。",
            "en", "Check available_types for the current subagent types grouped by subagent_spawn and"
                    + " task_tool. Also list capacity, live_subagents (alias subagents),"
                    + " closed_subagents and live_count/closed_count."
                    + " Use send_input for live instances and resume for closed ones."
    );

    private static final Map<String, String> SUBAGENT_SEND_INPUT_DESCRIPTION = Map.of(
            "cn", "向存活子代理追加任务并返回 task_id。等待超时且需要调整方向时用 interrupt=true 中断当前轮次。"
                    + "实例已关闭或被淘汰时先恢复。",
            "en", "Send follow-up work to a live subagent and return task_id. After wait times out, use"
                    + " interrupt=true if the active turn needs redirection. Resume closed or evicted"
                    + " instances first."
    );

    private static final Map<String, String> SUBAGENT_CLOSE_DESCRIPTION = Map.of(
            "cn", "关闭无需再用的子代理，返回关闭前状态并释放名额。已完成实例仍占用名额，"
                    + "有后续任务或刚按用户要求恢复的实例应保留。"
                    + "运行中先等待或中断，历史可恢复。",
            "en", "Close unneeded subagents, release their slots and return the previous status. Completed"
                    + " instances still occupy slots. Keep instances with pending follow-ups or just"
                    + " restored at the user\u2019s request."
                    + " Wait or interrupt before closing a running instance. History stays resumable."
    );

    private static final Map<String, String> SUBAGENT_RESUME_DESCRIPTION = Map.of(
            "cn", "从会话记录恢复已关闭或被淘汰的实例并占用名额。恢复后待命，"
                    + "restored=false 表示已在内存中。有新任务时用 subagent_send_input 后等待结果。",
            "en", "Restore a closed or evicted checkpoint and reclaim a slot. The instance stays idle."
                    + " restored=false means it is already live."
                    + " For new work, use subagent_send_input then wait."
    );

    /**
     * Guidance appended to {@code subagent_resume} when the restored instance stays idle, so the model
     * does not mistake the previous turn's outcome for the effect of this call.
     */
    private static final Map<String, String> SUBAGENT_RESUME_IDLE_MESSAGE = Map.of(
            "cn", "实例已就绪，本次 resume 未投递新任务；turn_outcome 描述恢复前的上一轮结果，"
                    + "不代表本次 resume 执行了新请求。"
                    + "仅要求恢复时保持待命；有后续消息时直接 subagent_send_input，再 subagent_wait。"
                    + "不要仅因 idle/completed 关闭实例或再次 resume。",
            "en", "Instance is ready; this resume call did not enqueue new work."
                    + " turn_outcome describes the previous turn before restoration;"
                    + " it does not mean this resume call executed a new request."
                    + " If only restoration was requested, leave it idle."
                    + " For follow-up work, use subagent_send_input, then subagent_wait."
                    + " Do not close or resume it again just because it is idle/completed."
    );

    private SubagentToolsPromptToolProviders() {
    }

    /**
     * Returns the bilingual spawn schema with {@code subagent_type}, {@code task_description},
     * {@code display_name}, {@code role} and {@code browser_capabilities}.
     *
     * @param language {@code cn} or {@code en}
     * @return JSON-schema style parameter map
     */
    public static Map<String, Object> getSubagentSpawnInputParams(String language) {
        boolean chinese = isChinese(language);
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("subagent_type", property("string",
                chinese ? "已注册的子代理类型名。" : "Registered subagent type name."));
        properties.put("task_description", property("string",
                chinese ? "子代理首轮的完整任务说明。" : "First-turn task prompt for the subagent."));
        properties.put("display_name", property("string",
                chinese ? "界面显示的简短名称。" : "Short UI name."));
        properties.put("role", property("string",
                chinese ? "用一句话说明子任务中的角色。" : "One-line role for this subtask."));
        properties.put("browser_capabilities", arrayProperty("string",
                chinese ? "仅 browser_agent 需要，纯 Core 任务用空列表。"
                        : "Required for browser_agent only; empty list for core-only tasks."));

        return objectSchema(properties, List.of("subagent_type", "task_description", "display_name", "role"));
    }

    /**
     * Returns the bilingual wait schema with {@code subagent_ids} and {@code timeout_ms}.
     *
     * @param language {@code cn} or {@code en}
     * @return JSON-schema style parameter map
     */
    public static Map<String, Object> getSubagentWaitInputParams(String language) {
        boolean chinese = isChinese(language);
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("subagent_ids", arrayProperty("string",
                chinese ? "要等待的子代理 ID。" : "Subagent ids to wait for."));
        properties.put("timeout_ms", property("integer", chinese
                ? "单位毫秒，默认 1800000，短任务可用 120000，上限 3600000。子代理每轮仍最多 30 分钟。"
                : "Milliseconds: default 1800000; quick 120000; max 3600000."
                        + " Child turn cap remains 30 minutes."));

        return objectSchema(properties, List.of("subagent_ids"));
    }

    /**
     * Returns the bilingual list schema. The tool takes no argument.
     *
     * @param language {@code cn} or {@code en}, unused because there is no property to describe
     * @return JSON-schema style parameter map
     */
    public static Map<String, Object> getSubagentListInputParams(String language) {
        return objectSchema(new LinkedHashMap<>(), List.of());
    }

    /**
     * Returns the bilingual send-input schema with {@code subagent_id}, {@code query} and
     * {@code interrupt}.
     *
     * @param language {@code cn} or {@code en}
     * @return JSON-schema style parameter map
     */
    public static Map<String, Object> getSubagentSendInputInputParams(String language) {
        boolean chinese = isChinese(language);
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("subagent_id", property("string",
                chinese ? "目标子代理 ID。" : "Target subagent id."));
        properties.put("query", property("string",
                chinese ? "发给子代理的后续任务。" : "Follow-up task prompt for the subagent."));
        properties.put("interrupt", property("boolean", chinese
                ? "为 true 时先中断当前轮次，再提交新任务。"
                : "Cancel the active turn before enqueueing the new input."));

        return objectSchema(properties, List.of("subagent_id", "query"));
    }

    /**
     * Returns the bilingual close schema with {@code subagent_id}.
     *
     * @param language {@code cn} or {@code en}
     * @return JSON-schema style parameter map
     */
    public static Map<String, Object> getSubagentCloseInputParams(String language) {
        boolean chinese = isChinese(language);
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("subagent_id", property("string", chinese
                ? "要关闭的子代理 ID（由 subagent_spawn 返回）。"
                : "Subagent id to close (from subagent_spawn)."));

        return objectSchema(properties, List.of("subagent_id"));
    }

    /**
     * Returns the bilingual resume schema with {@code subagent_id}.
     *
     * @param language {@code cn} or {@code en}
     * @return JSON-schema style parameter map
     */
    public static Map<String, Object> getSubagentResumeInputParams(String language) {
        boolean chinese = isChinese(language);
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("subagent_id", property("string", chinese
                ? "要从会话记录中恢复的子代理 ID。"
                : "Subagent id to restore from checkpointer."));

        return objectSchema(properties, List.of("subagent_id"));
    }

    /**
     * Returns the idle guidance shown for {@code subagent_resume}.
     *
     * @param language {@code cn} or {@code en}, anything else selects Chinese
     * @return guidance text, never {@code null}
     */
    public static String getSubagentResumeIdleMessage(String language) {
        return SUBAGENT_RESUME_IDLE_MESSAGE.getOrDefault(language, SUBAGENT_RESUME_IDLE_MESSAGE.get(DEFAULT_LANGUAGE));
    }

    private static boolean isChinese(String language) {
        return LANGUAGE_CN.equals(language);
    }

    private static Map<String, Object> property(String type, String description) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", type);
        property.put("description", description);
        return property;
    }

    private static Map<String, Object> arrayProperty(String itemType, String description) {
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", itemType);
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", "array");
        property.put("items", items);
        property.put("description", description);
        return property;
    }

    private static Map<String, Object> objectSchema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        return schema;
    }

    private static String localized(Map<String, String> descriptions, String language) {
        return descriptions.getOrDefault(language, descriptions.get(DEFAULT_LANGUAGE));
    }

    /**
     * Mirrors Python's {@code SubagentSpawnMetadataProvider}.
     */
    public static final class SubagentSpawnMetadataProvider implements ToolMetadataProvider {

        @Override
        public String getName() {
            return "subagent_spawn";
        }

        @Override
        public String getDescription(String language) {
            return localized(SUBAGENT_SPAWN_DESCRIPTION, language);
        }

        @Override
        public Map<String, Object> getInputParams(String language) {
            return getSubagentSpawnInputParams(language);
        }
    }

    /**
     * Mirrors Python's {@code SubagentWaitMetadataProvider}.
     */
    public static final class SubagentWaitMetadataProvider implements ToolMetadataProvider {

        @Override
        public String getName() {
            return "subagent_wait";
        }

        @Override
        public String getDescription(String language) {
            return localized(SUBAGENT_WAIT_DESCRIPTION, language);
        }

        @Override
        public Map<String, Object> getInputParams(String language) {
            return getSubagentWaitInputParams(language);
        }
    }

    /**
     * Mirrors Python's {@code SubagentListMetadataProvider}.
     */
    public static final class SubagentListMetadataProvider implements ToolMetadataProvider {

        @Override
        public String getName() {
            return "subagent_list";
        }

        @Override
        public String getDescription(String language) {
            return localized(SUBAGENT_LIST_DESCRIPTION, language);
        }

        @Override
        public Map<String, Object> getInputParams(String language) {
            return getSubagentListInputParams(language);
        }
    }

    /**
     * Mirrors Python's {@code SubagentSendInputMetadataProvider}.
     */
    public static final class SubagentSendInputMetadataProvider implements ToolMetadataProvider {

        @Override
        public String getName() {
            return "subagent_send_input";
        }

        @Override
        public String getDescription(String language) {
            return localized(SUBAGENT_SEND_INPUT_DESCRIPTION, language);
        }

        @Override
        public Map<String, Object> getInputParams(String language) {
            return getSubagentSendInputInputParams(language);
        }
    }

    /**
     * Mirrors Python's {@code SubagentCloseMetadataProvider}.
     */
    public static final class SubagentCloseMetadataProvider implements ToolMetadataProvider {

        @Override
        public String getName() {
            return "subagent_close";
        }

        @Override
        public String getDescription(String language) {
            return localized(SUBAGENT_CLOSE_DESCRIPTION, language);
        }

        @Override
        public Map<String, Object> getInputParams(String language) {
            return getSubagentCloseInputParams(language);
        }
    }

    /**
     * Mirrors Python's {@code SubagentResumeMetadataProvider}.
     */
    public static final class SubagentResumeMetadataProvider implements ToolMetadataProvider {

        @Override
        public String getName() {
            return "subagent_resume";
        }

        @Override
        public String getDescription(String language) {
            return localized(SUBAGENT_RESUME_DESCRIPTION, language);
        }

        @Override
        public Map<String, Object> getInputParams(String language) {
            return getSubagentResumeInputParams(language);
        }
    }
}
