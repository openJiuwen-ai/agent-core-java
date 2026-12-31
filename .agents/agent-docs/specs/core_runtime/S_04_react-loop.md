---
title: "ReAct iterations, termination and tool events"
author: antonjli
id: S_04_react-loop
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/singleagent/agents/ReActAgent.java
  - core/src/main/java/com/openjiuwen/core/singleagent/agents/ToolLifecycleOutputFactory.java
  - core/src/test/java/com/openjiuwen/core/singleagent/agents/ReActAgentLifecycleStateTest.java
  - core/src/test/java/com/openjiuwen/core/singleagent/agents/ReActAgentToolLifecycleStreamTest.java
---

# ReAct iterations, termination and tool events

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/singleagent/agents/ReActAgent.java), GitCode, 2026 (code repository).

A ReAct run owns an iteration counter and a termination reason. The synchronous and streaming paths expose the same lifecycle concepts. Iterations are zero-based, while the outer Harness counts task rounds from one.

## Model-to-tool handoff

1. Resolve a missing tool-call ID before writing the call to history. Keep that ID when reporting the result. A repeated call ID must fail before repeating a side effect.
2. The streaming path emits the tool call before its result. Invalid arguments and execution failures produce a pairable error result. A pending interactive interruption has no completed result yet.
3. Keep lifecycle indexes ordered across multiple tools and usage events. The invoke path returns the final response without emitting the stream's tool events.

## Termination

A text answer, an iteration budget and a model failure have different termination reasons. Concurrent sessions require independent snapshots even when the agent object is shared. Verify the final reason as well as the returned text. For blocked reads, see [Cancellation during a streaming agent call](S_05_stream-cancellation.md).

## Implementation and regression checks

[`ReActAgent`](../../../../core/src/main/java/com/openjiuwen/core/singleagent/agents/ReActAgent.java) · [`ToolLifecycleOutputFactory`](../../../../core/src/main/java/com/openjiuwen/core/singleagent/agents/ToolLifecycleOutputFactory.java)

- [`ReActAgentLifecycleStateTest`](../../../../core/src/test/java/com/openjiuwen/core/singleagent/agents/ReActAgentLifecycleStateTest.java) · `concurrentSessionsKeepLifecycleStateIsolated`
- [`ReActAgentToolLifecycleStreamTest`](../../../../core/src/test/java/com/openjiuwen/core/singleagent/agents/ReActAgentToolLifecycleStreamTest.java) · `repeatedCallIdFailsBeforeDuplicateSideEffects`
- [`ReActAgentToolLifecycleStreamTest`](../../../../core/src/test/java/com/openjiuwen/core/singleagent/agents/ReActAgentToolLifecycleStreamTest.java) · `streamDoesNotEmitToolResultForPendingToolInterrupt`
