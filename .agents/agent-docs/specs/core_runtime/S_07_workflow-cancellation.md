---
title: "Workflow cancellation and checkpoint rollback"
author: antonjli
id: S_07_workflow-cancellation
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/workflow/Workflow.java
  - core/src/main/java/com/openjiuwen/core/workflow/WorkflowCheckpointScope.java
  - core/src/main/java/com/openjiuwen/core/session/WorkflowCancellation.java
  - core/src/main/java/com/openjiuwen/core/graph/pregel/TaskExecutorPool.java
  - core/src/test/java/com/openjiuwen/core/workflow/WorkflowCheckpointScopeTest.java
  - core/src/test/java/com/openjiuwen/core/graph/pregel/TaskExecutorPoolCancellationTest.java
---

# Workflow cancellation and checkpoint rollback

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/workflow/Workflow.java), GitCode, 2026 (code repository).

A managed workflow invocation snapshots the previous graph checkpoint for its session and workflow. `WorkflowCheckpointScope` owns rollback of that checkpoint. The executor pool owns worker termination and collection of results.

## Exit paths

| Exit | Checkpoint effect |
| --- | --- |
| The invocation called `complete()` | Keep the completed state, even if cancellation arrives later. |
| Failure without cancellation | The scope performs no rollback. |
| Cancelled, incomplete execution with a prior checkpoint | Wait for quiescence, then restore the saved graph state. |
| Cancelled, incomplete execution with no prior checkpoint | Delete the entry created by the failed execution. |

A scope without a cancellation controller or a persistent store bypasses storage. For a cancelled failure, `close()` requests up to 30 seconds of quiescence before the store operation. Try-with-resources preserves a rollback exception as suppressed when execution already failed.

## Concurrent completion

A worker may complete as cancellation drains siblings. Check its routed result as well as cancellation of the outstanding work. Restoring a graph checkpoint does not undo an external tool's side effects.

## Implementation and regression checks

[`Workflow`](../../../../core/src/main/java/com/openjiuwen/core/workflow/Workflow.java) · [`WorkflowCheckpointScope`](../../../../core/src/main/java/com/openjiuwen/core/workflow/WorkflowCheckpointScope.java) · [`WorkflowCancellation`](../../../../core/src/main/java/com/openjiuwen/core/session/WorkflowCancellation.java) · [`TaskExecutorPool`](../../../../core/src/main/java/com/openjiuwen/core/graph/pregel/TaskExecutorPool.java)

- [`WorkflowCheckpointScopeTest`](../../../../core/src/test/java/com/openjiuwen/core/workflow/WorkflowCheckpointScopeTest.java) · `cancelledFailureRestoresPreviousCheckpoint`
- [`WorkflowCheckpointScopeTest`](../../../../core/src/test/java/com/openjiuwen/core/workflow/WorkflowCheckpointScopeTest.java) · `rollbackFailureIsSuppressedOnTheOriginalExecutionFailure`
- [`TaskExecutorPoolCancellationTest`](../../../../core/src/test/java/com/openjiuwen/core/graph/pregel/TaskExecutorPoolCancellationTest.java) · `cancellationPreservesAResultCompletedDuringDrain`
