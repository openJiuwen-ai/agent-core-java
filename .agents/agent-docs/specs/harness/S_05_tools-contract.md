---
title: "Tool visibility and terminal stream ordering"
author: antonjli
id: S_05_tools-contract
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/rails/ProgressiveToolRail.java
  - core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java
  - core/src/test/java/com/openjiuwen/harness/rails/ProgressiveToolRailModelRequestTest.java
  - core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentCompletionTimeoutToolPairingTest.java
---

# Tool visibility and terminal stream ordering

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/rails/ProgressiveToolRail.java), GitCode, 2026 (code repository).

There are two observation points for a tool. The model receives a filtered list before generation. The stream consumer sees correlated tool calls and outcomes once execution starts.

## Visibility

`ProgressiveToolRail` filters the tools in the model request and preserves tools loaded for that session. Capture the request after the hook. An assertion on the global registry would miss session-specific changes.

## A timeout during execution

Record tool call IDs and output IDs through termination. For an abort while a tool is running, the stream must account for its outcome before ending. For a timeout before the inner stream is registered, a late registration must observe the pending cancellation and avoid reading the model. Exercise each ordering with a latch so the test controls the race.

See [Cancellation during a streaming agent call](../core_runtime/S_05_stream-cancellation.md) for the underlying model reader.

## Implementation and regression checks

[`ProgressiveToolRail`](../../../../core/src/main/java/com/openjiuwen/harness/rails/ProgressiveToolRail.java) · [`DeepAgent`](../../../../core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java)

- [`ProgressiveToolRailModelRequestTest`](../../../../core/src/test/java/com/openjiuwen/harness/rails/ProgressiveToolRailModelRequestTest.java) · `testNativeBeforeModelCallFiltersModelRequestTools`
- [`ProgressiveToolRailModelRequestTest`](../../../../core/src/test/java/com/openjiuwen/harness/rails/ProgressiveToolRailModelRequestTest.java) · `testNativeBeforeModelCallKeepsSessionLoadedTools`
- [`DeepAgentCompletionTimeoutToolPairingTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentCompletionTimeoutToolPairingTest.java) · `terminalAnswerMustNotLeaveRunningToolWithoutToolOutput`
- [`DeepAgentCompletionTimeoutToolPairingTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentCompletionTimeoutToolPairingTest.java) · `timeoutBeforeInnerStreamRegistrationStillCancelsItsModelRead`
- [`DeepAgentCompletionTimeoutToolPairingTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentCompletionTimeoutToolPairingTest.java) · `userAbortWaitsForToolOutcomeBeforeTerminal`
