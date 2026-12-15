---
title: "Member submission, failure and streaming rounds"
author: antonjli
id: S_05_member-spawn-and-stream
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/spawn/InProcessSpawn.java
  - core/src/main/java/com/openjiuwen/agentteams/agent/SpawnManager.java
  - core/src/main/java/com/openjiuwen/agentteams/agent/StreamController.java
  - core/src/test/java/com/openjiuwen/agentteams/spawn/InProcessSpawnFailureTest.java
  - core/src/test/java/com/openjiuwen/agentteams/agent/StreamControllerCompatibilityTest.java
---

# Member submission, failure and streaming rounds

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/spawn/InProcessSpawn.java), GitCode, 2026 (code repository).

An in-process member can fail during executor submission or after the executor starts the member. The spawn handle and its future must preserve which boundary failed.

## Worker lifetime

- Rejected submission releases the member resources acquired so far. Preserve a cleanup exception as suppressed on the original failure.
- A started worker runs with the member session. Restore the calling context when it exits. The member failure remains observable through the future.
- Cancellation before execution must prevent a delayed executor from running the member later. A cancellation in that window does not represent an execution failure.

## Round retries

`StreamController` inspects task-failure chunks for a retryable code. For code `181001`, the retry path can replace the query with the resume query and withhold the failed attempt's terminal chunk. Exhausting the retry budget raises the round failure. A new submission and an in-round retry have different ownership of the member.

## Implementation and regression checks

[`InProcessSpawn`](../../../../core/src/main/java/com/openjiuwen/agentteams/spawn/InProcessSpawn.java) · [`SpawnManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/SpawnManager.java) · [`StreamController`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/StreamController.java)

- [`InProcessSpawnFailureTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/spawn/InProcessSpawnFailureTest.java) · `submissionFailureRetainsCleanupAsSuppressed`
- [`InProcessSpawnFailureTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/spawn/InProcessSpawnFailureTest.java) · `executionFailureRetainsCleanupAndRestoresSession`
- [`StreamControllerCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/StreamControllerCompatibilityTest.java) · `executeRoundShouldRetryOn181001AndOnlyQueueFinalChunk`
