---
title: "Cancellation during a streaming agent call"
author: antonjli
id: S_05_stream-cancellation
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/singleagent/agents/ReActAgent.java
  - core/src/main/java/com/openjiuwen/core/session/AgentSessionApi.java
  - core/src/test/java/com/openjiuwen/core/singleagent/agents/ReActAgentStreamCancelTest.java
---

# Cancellation during a streaming agent call

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/singleagent/agents/ReActAgent.java), GitCode, 2026 (code repository).

The cancellation request can arrive at any point between submitting the worker and consuming the final model chunk. The active worker and iterator need cleanup even when they become visible after cancellation.

## Timing matrix

| Timing | Required observation |
| --- | --- |
| Before the worker starts | The registration is released even if the worker body never runs. |
| Before the model iterator is registered | A late iterator is closed before the first read. |
| During a blocked read | Interrupt the worker and close its active read. A caller must be able to reuse the session after cleanup. |
| During tool execution | Preserve the outcome of the in-flight tool and stop further model calls. |
| After normal exhaustion | Closing an exhausted stream preserves its normal terminal result. |

## Regression boundary

Use a controllable iterator and a latch to hold one of these windows open. Checking only the cancellation flag misses a reader that is still blocked or a registration that prevents the next invocation. See [DeepAgent session admission and shutdown](../harness/S_02_deep-agent-architecture.md) for the enclosing session guard.

## Implementation and regression checks

[`ReActAgent`](../../../../core/src/main/java/com/openjiuwen/core/singleagent/agents/ReActAgent.java) · [`AgentSessionApi`](../../../../core/src/main/java/com/openjiuwen/core/session/AgentSessionApi.java)

- [`ReActAgentStreamCancelTest`](../../../../core/src/test/java/com/openjiuwen/core/singleagent/agents/ReActAgentStreamCancelTest.java) · `requestCancelBeforeIteratorRegistrationClosesWithoutReading`
- [`ReActAgentStreamCancelTest`](../../../../core/src/test/java/com/openjiuwen/core/singleagent/agents/ReActAgentStreamCancelTest.java) · `requestCancelClosesBlockedModelStreamAndAllowsSessionReuse`
- [`ReActAgentStreamCancelTest`](../../../../core/src/test/java/com/openjiuwen/core/singleagent/agents/ReActAgentStreamCancelTest.java) · `normalStreamExhaustionDoesNotPublishCancelledResult`
