---
title: "DeepAgent session admission and shutdown"
author: antonjli
id: S_02_deep-agent-architecture
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java
  - core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentConcurrentSessionGuardTest.java
  - core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentTaskLoopCancellationTest.java
  - core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentLifecycleTest.java
---

# DeepAgent session admission and shutdown

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java), GitCode, 2026 (code repository).

`DeepAgent` owns the set of session IDs currently inside its task loop. Scope a concurrency claim to the agent instance, the entry path and the requested session ID.

## Admission

| Situation | Expected behavior |
| --- | --- |
| A task loop already holds this session ID on the same agent | The duplicate fails with `IllegalStateException` before it can drive another loop. |
| The previous loop has exited | The guard releases the ID. A later call can enter with the same ID. |
| Two sessions are active and one receives a scoped abort | The other session can continue until its own stop condition. |

The guard gives no process-wide limit on parallel calls. Provider lookup, executor capacity and model transport can impose separate constraints. See [Agent identity and resource lookup](../core_runtime/S_01_runtime-data-compatibility.md).

## Exit paths

Exercise normal return, abort and exceptional exit while holding a model call open with a latch. Test reuse after release. When the owner destroys the agent, check that callbacks and the scheduler thread are released and that a second destroy is safe. This cleanup covers a longer lifetime than one [Task rounds, pause and checkpoint evidence](S_03_task-loop.md) invocation.

## Implementation and regression checks

[`DeepAgent`](../../../../core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java)

- [`DeepAgentConcurrentSessionGuardTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentConcurrentSessionGuardTest.java) · `concurrentSameSessionIdRejectsDuplicate`
- [`DeepAgentConcurrentSessionGuardTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentConcurrentSessionGuardTest.java) · `sequentialSameSessionIdAllowsReuse`
- [`DeepAgentTaskLoopCancellationTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentTaskLoopCancellationTest.java) · `scopedAbortLeavesOtherSessionRunningUntilItsOwnAbort`
- [`DeepAgentLifecycleTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentLifecycleTest.java) · `destroyIsIdempotent`
- [`DeepAgentLifecycleTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentLifecycleTest.java) · `destroyReleasesGlobalCallbacks`
- [`DeepAgentLifecycleTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentLifecycleTest.java) · `destroyStopsTaskSchedulerThread`
