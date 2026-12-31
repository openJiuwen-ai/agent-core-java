---
title: "Step ownership, pause and recovery"
author: antonjli
id: S_02_session-step-checkpoints
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/session/checkpointer/step/StepCursor.java
  - core/src/main/java/com/openjiuwen/core/session/checkpointer/step/StepCheckpointRecoveryService.java
  - core/src/main/java/com/openjiuwen/core/session/checkpointer/Checkpointer.java
  - core/src/test/java/com/openjiuwen/core/session/checkpointer/step/StepCheckpointOwnershipTest.java
  - core/src/test/java/com/openjiuwen/core/session/checkpointer/step/StepPauseResumeTest.java
---

# Step ownership, pause and recovery

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/session/checkpointer/step/StepCursor.java), GitCode, 2026 (code repository).

A step cursor records the execution owner and the position from which recovery can proceed. The session checkpointer persists the cursor. The recovery service decides whether to process it.

## State transitions

| Input | Transition or decision |
| --- | --- |
| A pause reaches a supported boundary | Save the paused cursor and the associated metadata together. A failed save must preserve the previous committed evidence. |
| Startup scans unfinished work | Handle eligible leftovers under their recorded owner. Leave a deliberate pause for an explicit resume. |
| A caller resumes a known paused cursor | The backend restores the running position. The service remembers the processed marker for this process. |
| A caller repeats an already processed cursor | The recovery service can return `SKIPPED_ALREADY_PROCESSED`. A blank or unresolved session ID yields `MARKED_LOST`. |

## Identity and restart

The processed marker includes tenant, session, agent and sequence, with a legacy-key field for older cursors. Equal sequence numbers in two conversations can both be valid. Changing a timestamp alone must not turn a previously processed position into new work. The in-process marker and the backend's durable paused state have different lifetimes.

See [Task rounds, pause and checkpoint evidence](../harness/S_03_task-loop.md) for the phase boundaries recorded by a task loop.

## Implementation and regression checks

[`StepCursor`](../../../../core/src/main/java/com/openjiuwen/core/session/checkpointer/step/StepCursor.java) · [`StepCheckpointRecoveryService`](../../../../core/src/main/java/com/openjiuwen/core/session/checkpointer/step/StepCheckpointRecoveryService.java) · [`Checkpointer`](../../../../core/src/main/java/com/openjiuwen/core/session/checkpointer/Checkpointer.java)

- [`StepCheckpointOwnershipTest`](../../../../core/src/test/java/com/openjiuwen/core/session/checkpointer/step/StepCheckpointOwnershipTest.java) · `dedupDistinguishesSessionsAndAgentsWithTheSameSequence`
- [`StepPauseResumeTest`](../../../../core/src/test/java/com/openjiuwen/core/session/checkpointer/step/StepPauseResumeTest.java) · `recoveryScanSkipsPausedSessions`
- [`StepPauseResumeTest`](../../../../core/src/test/java/com/openjiuwen/core/session/checkpointer/step/StepPauseResumeTest.java) · `pauseFailureInjectionLeavesNoHalfWrite`
