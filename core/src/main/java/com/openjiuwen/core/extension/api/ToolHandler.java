/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.extension.api;

import java.util.Map;

/**
 * 工具处理函数式接口。
 *
 * <p>插件开发者通过 lambda 实现此接口并交给 {@link Plugin#registerTool} 注册，
 * 无需接触底层 {@code EventHandler} 与 DTO。
 *
 * @since 2026-12-17
 */
@FunctionalInterface
public interface ToolHandler {
    /**
     * 处理一次工具调用。
     *
     * @param toolName 工具名称
     * @param args     工具参数（键值对，不可变）
     * @return 执行结果
     */
    ToolResult handle(String toolName, Map<String, Object> args);
}
