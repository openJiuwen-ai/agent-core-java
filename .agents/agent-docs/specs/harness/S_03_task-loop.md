---
title: "Task rounds, pause and checkpoint evidence"
author: antonjli
id: S_03_task-loop
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java
  - core/src/main/java/com/openjiuwen/harness/task_loop/LoopCoordinator.java
  - core/src/main/java/com/openjiuwen/harness/task_loop/LoopQueues.java
  - core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentTaskLoopRoundTest.java
  - core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentPhaseStepCheckpointTest.java
  - core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentPauseResumeTest.java
  - core/src/test/java/com/openjiuwen/harness/task_loop/LoopQueuesTest.java
---

# Task rounds, pause and checkpoint evidence

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java), GitCode, 2026 (code repository).

`LoopCoordinator` tracks iteration, usage, abort and stop conditions. `LoopQueues` separates steering from follow-up input. Polling `hasFollowUp` leaves the queued message available to the consumer.

## A round seen through two interfaces

1. The caller sees round numbers starting at one. With step persistence enabled, a completed round leaves a `PHASE` record with status `COMPLETED`.
2. In the two-round success case the second sequence increases and the latest cursor points at that final record. A failed round leaves evidence with status `FAILED` and an error in the round result.
3. A persisted user pause can stop the loop with `result_type=paused`. An unpersisted request can leave it running to an answer. When the round itself fails, the result can retain its error shape even with a persisted pause cursor.

Read the returned result and the saved cursor independently when testing recovery. The cursor owner and recovery scan are covered by [Step ownership, pause and recovery](../core_runtime/S_02_session-step-checkpoints.md).

## Implementation and regression checks

[`DeepAgent`](../../../../core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java) · [`LoopCoordinator`](../../../../core/src/main/java/com/openjiuwen/harness/task_loop/LoopCoordinator.java) · [`LoopQueues`](../../../../core/src/main/java/com/openjiuwen/harness/task_loop/LoopQueues.java)

- [`DeepAgentTaskLoopRoundTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentTaskLoopRoundTest.java) · `taskLoopRoundsAreOneBasedAndIncrement`
- [`DeepAgentPhaseStepCheckpointTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentPhaseStepCheckpointTest.java) · `taskLoopRoundsPersistPhaseBoundaries`
- [`DeepAgentPhaseStepCheckpointTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentPhaseStepCheckpointTest.java) · `failedRoundRecordsFailedEvidence`
- [`DeepAgentPauseResumeTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentPauseResumeTest.java) · `persistedPauseEndsTheTaskLoopAsPaused`
- [`DeepAgentPauseResumeTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentPauseResumeTest.java) · `unpersistedPauseKeepsTheTaskLoopRunning`
- [`DeepAgentPauseResumeTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentPauseResumeTest.java) · `pauseAtErrorRoundKeepsTheErrorShape`
- [`LoopQueuesTest`](../../../../core/src/test/java/com/openjiuwen/harness/task_loop/LoopQueuesTest.java) · `hasFollowUpDoesNotConsume`
