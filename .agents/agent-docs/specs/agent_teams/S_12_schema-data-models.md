---
title: "Member and execution state machines"
author: antonjli
id: S_12_schema-data-models
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/schema/status/ExecutionStatus.java
  - core/src/main/java/com/openjiuwen/agentteams/schema/status/MemberStatus.java
  - core/src/main/java/com/openjiuwen/agentteams/tools/TeamBackend.java
  - core/src/test/java/com/openjiuwen/agentteams/schema/team/TeamSchemaCompatibilityTest.java
  - core/src/test/java/com/openjiuwen/agentteams/tools/TeamToolsCompatibilityTest.java
---

# Member and execution state machines

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/schema/status/ExecutionStatus.java), GitCode, 2026 (code repository).

The roster records whether a member is available. The execution state records the progress of a particular run. Keeping both dimensions avoids inferring whether work completed from a member's availability.

## Representative transitions

| Dimension | Path |
| --- | --- |
| Normal execution | `IDLE → STARTING → RUNNING → COMPLETING → COMPLETED → IDLE` |
| Cancellation | `RUNNING → CANCEL_REQUESTED → CANCELLING → CANCELLED → IDLE` |
| Member work | `READY → BUSY → READY` |
| Member shutdown | `READY → SHUTDOWN_REQUESTED → SHUTDOWN` |

Normal transitions out of `SHUTDOWN` are rejected. A recoverable error can instead move a member from `READY` to `ERROR` and back. Failure and timeout also have execution-specific paths back to idle.

## Recovery exception

The backend exposes a forced status update used for recovery. Keep ordinary transition validation on normal writes. A recovery test must cover the forced path explicitly, otherwise it may pass even after normal validation is accidentally bypassed.

## Implementation and regression checks

[`ExecutionStatus`](../../../../core/src/main/java/com/openjiuwen/agentteams/schema/status/ExecutionStatus.java) · [`MemberStatus`](../../../../core/src/main/java/com/openjiuwen/agentteams/schema/status/MemberStatus.java) · [`TeamBackend`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamBackend.java)

- [`TeamSchemaCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/schema/team/TeamSchemaCompatibilityTest.java) · `executionStatus_runningToCancelRequestedIsValid`
- [`TeamSchemaCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/schema/team/TeamSchemaCompatibilityTest.java) · `memberStatus_noTransitionFromShutdown`
- [`TeamToolsCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/tools/TeamToolsCompatibilityTest.java) · `backendForceStatusUpdateShouldPreserveRecoveryStateMachineBypass`
