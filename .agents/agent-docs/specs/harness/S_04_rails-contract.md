---
title: "Callback adaptation and tool decisions"
author: antonjli
id: S_04_rails-contract
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/rails/DeepAgentRail.java
  - core/src/main/java/com/openjiuwen/core/singleagent/rail/AgentRail.java
  - core/src/main/java/com/openjiuwen/harness/rails/CallbackContext.java
  - core/src/main/java/com/openjiuwen/core/singleagent/rail/AgentCallbackContext.java
  - core/src/test/java/com/openjiuwen/harness/rails/DeepAgentRailAgentBridgeTest.java
---

# Callback adaptation and tool decisions

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/rails/DeepAgentRail.java), GitCode, 2026 (code repository).

A Harness rail can override callbacks that receive `CallbackContext`. The bridge exposes the corresponding events to the core agent. An empty rail contributes no callbacks through this adapter.

## Tool handoff

- On entry, unpack the tool name and arguments from the agent callback inputs for the Harness hook.
- On return, copy rewrites back to the native inputs. The tool name, arguments and supplied result can all change during a skip.
- A rejection maps to `_skip_tool` in the outer context, with error details available to the consumer. Checking only the inner callback's return value misses that write-back.

For regression coverage, fire the callback obtained from the rail, then inspect the original agent context. A direct call to the hook bypasses the adapter that transports the decision. The permission decision itself is covered by [Permission checks and effective rules](S_08_security-engine.md).

## Implementation and regression checks

[`DeepAgentRail`](../../../../core/src/main/java/com/openjiuwen/harness/rails/DeepAgentRail.java) · [`AgentRail`](../../../../core/src/main/java/com/openjiuwen/core/singleagent/rail/AgentRail.java) · [`CallbackContext`](../../../../core/src/main/java/com/openjiuwen/harness/rails/CallbackContext.java) · [`AgentCallbackContext`](../../../../core/src/main/java/com/openjiuwen/core/singleagent/rail/AgentCallbackContext.java)

- [`DeepAgentRailAgentBridgeTest`](../../../../core/src/test/java/com/openjiuwen/harness/rails/DeepAgentRailAgentBridgeTest.java) · `emptyDeepAgentRailRegistersNoCallbacks`
- [`DeepAgentRailAgentBridgeTest`](../../../../core/src/test/java/com/openjiuwen/harness/rails/DeepAgentRailAgentBridgeTest.java) · `beforeToolCallWritesSkipAndRewritesBackToAgentCallbackContext`
- [`DeepAgentRailAgentBridgeTest`](../../../../core/src/test/java/com/openjiuwen/harness/rails/DeepAgentRailAgentBridgeTest.java) · `beforeToolCallRejectMapsToSkipTool`
