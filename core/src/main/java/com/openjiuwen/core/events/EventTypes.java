/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.core.events;

/**
 * Canonical event type identifiers.
 *
 * <p>Every event type that a plugin can subscribe to is declared here. The identifiers are wire
 * stable: they appear in plugin descriptors, audit logs and platform configuration, so renaming one
 * is a breaking change. The grouping mirrors the extension points of the Python reference
 * implementation.</p>
 *
 * @since 2026-12-17
 */
public final class EventTypes {
    // ---- package.* : lifecycle notifications around install / uninstall / enable / disable (8) ----

    /** Fired before a package is installed; handlers may veto by returning {@code Boolean.FALSE}. */
    public static final String PACKAGE_PRE_INSTALL = "package.pre_install";

    /** Fired after a package has been installed. */
    public static final String PACKAGE_POST_INSTALL = "package.post_install";

    /** Fired before a package is uninstalled; handlers may veto. */
    public static final String PACKAGE_PRE_UNINSTALL = "package.pre_uninstall";

    /** Fired after a package has been uninstalled. */
    public static final String PACKAGE_POST_UNINSTALL = "package.post_uninstall";

    /** Fired before a package is enabled; handlers may veto. */
    public static final String PACKAGE_PRE_ENABLE = "package.pre_enable";

    /** Fired after a package has been enabled. */
    public static final String PACKAGE_POST_ENABLE = "package.post_enable";

    /** Fired before a package is disabled; handlers may veto. */
    public static final String PACKAGE_PRE_DISABLE = "package.pre_disable";

    /** Fired after a package has been disabled. */
    public static final String PACKAGE_POST_DISABLE = "package.post_disable";

    // ---- extension.* : prepare / publish / retire of handler declarations (3) ----

    /** Prepare stage: the plugin creates handlers through the registrar. */
    public static final String EXTENSION_PREPARE = "extension.prepare";

    /** Publish stage: collected declarations become live handlers. */
    public static final String EXTENSION_PUBLISH = "extension.publish";

    /** Retire stage: handlers are withdrawn from the bus. */
    public static final String EXTENSION_RETIRE = "extension.retire";

    // ---- tool.* : tool registration, invocation and permission checks (3) ----

    /** Tool registration. */
    public static final String TOOL_REGISTER = "tool.register";

    /** Tool invocation; filterable by tool name. */
    public static final String TOOL_CALL = "tool.call";

    /** Tool permission check; filterable by tool name. */
    public static final String TOOL_CHECK = "tool.check";

    // ---- prompt.* : prompt fragments, composition and attachments (3) ----

    /** Prompt section contribution; filterable by section name. */
    public static final String PROMPT_SECTION = "prompt.section";

    /** Prompt composition; filterable by model and trait. */
    public static final String PROMPT_COMPOSE = "prompt.compose";

    /** Prompt attachment. */
    public static final String PROMPT_ATTACHMENT = "prompt.attachment";

    // ---- mcp.* : MCP server registration, connection and invocation (3) ----

    /** MCP server registration. */
    public static final String MCP_REGISTER = "mcp.register";

    /** MCP connection establishment. */
    public static final String MCP_CONNECT = "mcp.connect";

    /** MCP tool invocation. */
    public static final String MCP_CALL = "mcp.call";

    // ---- agent.* : agent registration and sub-agent spawning (2) ----

    /** Agent registration. */
    public static final String AGENT_REGISTER = "agent.register";

    /** Sub-agent spawn. */
    public static final String AGENT_SPAWN = "agent.spawn";

    // ---- fs.* : filesystem interception points (6) ----

    /** File read. */
    public static final String FS_READ = "fs.read";

    /** File write. */
    public static final String FS_WRITE = "fs.write";

    /** Directory listing. */
    public static final String FS_LIST = "fs.list";

    /** File status query. */
    public static final String FS_STAT = "fs.stat";

    /** File existence check. */
    public static final String FS_EXISTS = "fs.exists";

    /** Ancestor directory enumeration. */
    public static final String FS_ANCESTORS = "fs.ancestors";

    // ---- state.* / store.* : scoped state and durable storage (6) ----

    /** Read a scoped state value. */
    public static final String STATE_GET = "state.get";

    /** Write a scoped state value. */
    public static final String STATE_SET = "state.set";

    /** Read a durable store entry. */
    public static final String STORE_GET = "store.get";

    /** Write a durable store entry. */
    public static final String STORE_SET = "store.set";

    /** Delete a durable store entry. */
    public static final String STORE_DELETE = "store.delete";

    /** Enumerate durable store keys. */
    public static final String STORE_KEYS = "store.keys";

    // ---- turn.* : conversational turn boundaries (3) ----

    /** A turn started. */
    public static final String TURN_START = "turn.start";

    /** A turn advanced by one step. */
    public static final String TURN_STEP = "turn.step";

    /** A turn completed. */
    public static final String TURN_COMPLETE = "turn.complete";

    // ---- ops.* : builder assembly (1) ----

    /** Build a handler-ops bundle. */
    public static final String OPS_BUILD = "ops.build";

    private EventTypes() {
    }
}
