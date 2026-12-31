# Follow a Java agent invocation

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

The static [`Runner`](../../../../core/src/main/java/com/openjiuwen/core/runner/Runner.java) exposes entry points accepting an agent ID or an object. The identifier selects a resource provider. An object already supplied by the caller has an identity before the call enters the runner.

```mermaid
flowchart LR
    ID["Agent ID"] --> RM["ResourceMgr and AgentManager"]
    RM --> OBJ["Resolved agent"]
    APP["Caller with agent"] --> OBJ
    OBJ --> RUN["Invocation and session"]
    RUN --> CTX["Context and model request"]
    CTX --> T["Tool call and outcome"]
    T --> CTX
    RUN --> CP["Session checkpoint"]
```

## Three owners to identify

| Owner | Lifetime | Failure to probe |
| --- | --- | --- |
| Resource manager | Shared by users of the process Runner | Duplicate registration or incomplete tool removal. |
| Agent and invocation | Depends on the supplied instance and session | A cancelled reader or a stale tool result surviving into a later call. |
| Checkpointer | Configured by the Runner or supplied by the application | An intentional pause replayed as an abandoned execution. |

For a concurrent run, record the provider's returned object identity, session ID and active calls separately. Ten worker threads alone reveal none of these values. A [ReAct invocation](../../specs/core_runtime/S_04_react-loop.md) has a different admission boundary from a [Harness task loop](../../specs/harness/S_02_deep-agent-architecture.md) or a [named team](../../specs/agent_teams/S_06_runtime-pool-dispatch.md).

## Trace a failure

1. Start with [Runner configuration and resource ownership](../../specs/core_runtime/S_03_runner-lifecycle.md) and verify the effective checkpointer.
2. For a stopped model reader, follow [Cancellation during a streaming agent call](../../specs/core_runtime/S_05_stream-cancellation.md). For a workflow worker, inspect [Workflow cancellation and checkpoint rollback](../../specs/core_runtime/S_07_workflow-cancellation.md).
3. Look up the saved owner and sequence in [Step ownership, pause and recovery](../../specs/core_runtime/S_02_session-step-checkpoints.md). Compare them to the running session before interpreting the result of a restart.

The [interrupt and resume example](../../../../examples/react_agent/ReActInterruptResumeExample.java) is a caller-side starting point.
