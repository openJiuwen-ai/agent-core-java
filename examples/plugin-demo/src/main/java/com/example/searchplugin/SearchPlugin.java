package com.example.searchplugin;

import com.openjiuwen.core.events.HandlerLevel;
import com.openjiuwen.core.extension.api.Plugin;
import com.openjiuwen.core.extension.api.ToolResult;

import java.util.List;
import java.util.Map;

/**
 * 一个最小可用的插件示例。
 *
 * <p>演示三种注册能力 + 生命周期回调：
 * <ol>
 *   <li>{@code registerTool} —— 注册一个可供 LLM 调用的工具</li>
 *   <li>{@code registerPromptSection} —— 向系统提示词贡献一个片段</li>
 *   <li>{@code onEvent} —— 高级：直接订阅任意事件类型</li>
 * </ol>
 *
 * <p>开发者只需继承 {@link Plugin}、实现 {@code onRegister()}，
 * 不需要接触 EventTypes / MatchPattern / HandlerLevel 等底层概念。
 */
public class SearchPlugin extends Plugin {

    @Override
    protected void onRegister() {
        // 1) 注册搜索工具：插件收到自己名字的 tool.call 时被执行
        registerTool("search", (name, args) -> {
            String query = String.valueOf(args.getOrDefault("query", ""));
            return ToolResult.ok(Map.of(
                    "query", query,
                    "results", doSearch(query)));
        });

        // 2) 注册 Prompt 片段：链式追加在上一片段之后
        registerPromptSection("search_hint", (input, prev) ->
                (prev == null || prev.isEmpty() ? "" : prev + "\n\n")
                        + "## 搜索提示\n你可以使用 search 工具来搜索信息。");

        // 3) 高级：直接订阅自定义事件（此处统计 turn.start 触发次数）
        onEvent("state.get", (input, prev) -> "demo-state-value", null,
                HandlerLevel.BUILTIN);
    }

    @Override
    protected void onDestroy() {
        // 注意：插件类由插件类加载器加载，其静态状态与宿主 classpath 上的同名类相互隔离。
        // onDestroy 是否被回调以此日志为准（宿主无法直接读插件类加载器里的静态字段）。
        System.out.println("[SearchPlugin] onDestroy: 释放搜索索引等资源");
    }

    private static List<String> doSearch(String query) {
        // 演示用假搜索
        return List.of("result-1 for '" + query + "'", "result-2 for '" + query + "'");
    }
}
