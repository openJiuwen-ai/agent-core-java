---
title: "Task completion and stop conditions"
author: antonjli
id: S_11_goal-and-evaluation
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/rails/TaskCompletionRail.java
  - core/src/main/java/com/openjiuwen/harness/task_loop/LoopCoordinator.java
  - core/src/main/java/com/openjiuwen/harness/schema/CompletionPromiseEvaluator.java
  - core/src/main/java/com/openjiuwen/harness/schema/MaxRoundsEvaluator.java
  - core/src/main/java/com/openjiuwen/harness/schema/TokenBudgetEvaluator.java
  - core/src/test/java/com/openjiuwen/harness/task_loop/LoopCoordinatorTest.java
  - core/src/test/java/com/openjiuwen/harness/schema/StopConditionTest.java
  - core/src/test/java/com/openjiuwen/harness/TaskCompletionExtensionsMissingTest.java
---

# Task completion and stop conditions

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/rails/TaskCompletionRail.java), GitCode, 2026 (code repository).

A task can stop because it reached a budget, the caller aborted it or the completion evaluator accepted the model's result. Preserve the reason alongside the final round when investigating an early return.

## Stateful checks

- A maximum round count and a token budget stop at their thresholds. Check the value just below the threshold as well as the boundary.
- A completion promise can require consecutive confirmations. With two required, a missing promise between two positive observations breaks the sequence. A restored evaluator must retain the applicable confirmation state.
- The coordinator can stop immediately on abort. Reset it before following an independent task so the previous stop state cannot carry over.

Inspect the persisted round outcome separately in [Task rounds, pause and checkpoint evidence](S_03_task-loop.md). A budget stop alone gives no evidence that a user pause was persisted.

## Implementation and regression checks

[`TaskCompletionRail`](../../../../core/src/main/java/com/openjiuwen/harness/rails/TaskCompletionRail.java) · [`LoopCoordinator`](../../../../core/src/main/java/com/openjiuwen/harness/task_loop/LoopCoordinator.java) · [`CompletionPromiseEvaluator`](../../../../core/src/main/java/com/openjiuwen/harness/schema/CompletionPromiseEvaluator.java) · [`MaxRoundsEvaluator`](../../../../core/src/main/java/com/openjiuwen/harness/schema/MaxRoundsEvaluator.java) · [`TokenBudgetEvaluator`](../../../../core/src/main/java/com/openjiuwen/harness/schema/TokenBudgetEvaluator.java)

- [`LoopCoordinatorTest`](../../../../core/src/test/java/com/openjiuwen/harness/task_loop/LoopCoordinatorTest.java) · `testAbortStopsImmediately`
- [`LoopCoordinatorTest`](../../../../core/src/test/java/com/openjiuwen/harness/task_loop/LoopCoordinatorTest.java) · `testResetClearsState`
- [`StopConditionTest`](../../../../core/src/test/java/com/openjiuwen/harness/schema/StopConditionTest.java) · `maxRoundsStopsAtThreshold`
- [`StopConditionTest`](../../../../core/src/test/java/com/openjiuwen/harness/schema/StopConditionTest.java) · `tokenBudgetStopsAtThreshold`
- [`StopConditionTest`](../../../../core/src/test/java/com/openjiuwen/harness/schema/StopConditionTest.java) · `completionPromiseStateRoundTrips`
- [`TaskCompletionExtensionsMissingTest`](../../../../core/src/test/java/com/openjiuwen/harness/TaskCompletionExtensionsMissingTest.java) · `completionPromiseEvaluatorRequiresConsecutiveConfirmations`
- [`TaskCompletionExtensionsMissingTest`](../../../../core/src/test/java/com/openjiuwen/harness/TaskCompletionExtensionsMissingTest.java) · `completionPromiseEvaluatorAbsentClearsState`
