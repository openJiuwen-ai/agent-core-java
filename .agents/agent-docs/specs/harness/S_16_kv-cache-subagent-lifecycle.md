---
title: "Subagent identity and cache scope"
author: antonjli
id: S_16_kv-cache-subagent-lifecycle
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/tools/subagent/TaskTool.java
  - core/src/main/java/com/openjiuwen/harness/kvcache/KVCacheSubagentLifecycle.java
  - core/src/main/java/com/openjiuwen/harness/task_loop/SessionSpawnExecutor.java
  - core/src/test/java/com/openjiuwen/harness/tools/subagent/TaskToolPythonParityTest.java
---

# Subagent identity and cache scope

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/tools/subagent/TaskTool.java), GitCode, 2026 (code repository).

Two call paths produce child IDs. The choice affects reuse across calls and isolation between parent cache scopes.

## Task tool

A configured stable type can use a predictable ID. For example, parent `p` and stable type `custom_agent` yield `p_sub_custom_agent`. A type outside that list in the same fixture gets an additional eight hexadecimal characters. This is the `tools.subagent.TaskTool` path.

## Session spawn and cache scope

`resolveSubSessionId` honors nonblank `sub_session_id` metadata first. Otherwise it derives the ID from the parent and task, using `unknown` for an empty task ID. `scopeSubSessionId` keeps the ID when the parent cache ID is blank or equals the runtime parent. A different cache ID adds a short digest suffix.

The tests below exercise the tool's stable-type selection. For the metadata and digest branches, follow the lifecycle helper directly. A stable string alone gives no guarantee that a model backend retained the corresponding cache.

## Implementation and regression checks

[`TaskTool`](../../../../core/src/main/java/com/openjiuwen/harness/tools/subagent/TaskTool.java) · [`KVCacheSubagentLifecycle`](../../../../core/src/main/java/com/openjiuwen/harness/kvcache/KVCacheSubagentLifecycle.java) · [`SessionSpawnExecutor`](../../../../core/src/main/java/com/openjiuwen/harness/task_loop/SessionSpawnExecutor.java)

- [`TaskToolPythonParityTest`](../../../../core/src/test/java/com/openjiuwen/harness/tools/subagent/TaskToolPythonParityTest.java) · `taskToolReusesStickyBrowserSubsessionId`
- [`TaskToolPythonParityTest`](../../../../core/src/test/java/com/openjiuwen/harness/tools/subagent/TaskToolPythonParityTest.java) · `buildSubSessionIdHonorsConfiguredStableTypes`
- [`TaskToolPythonParityTest`](../../../../core/src/test/java/com/openjiuwen/harness/tools/subagent/TaskToolPythonParityTest.java) · `taskToolUsesConfiguredStableSubSessionTypes`
