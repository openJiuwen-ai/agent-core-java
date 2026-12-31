# Task loop, tool stream and checkpoints

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

This sequence focuses on a task-loop invocation using the inner ReAct agent and step persistence. A caller can also use the core agent directly.

```mermaid
sequenceDiagram
    participant C as Caller
    participant H as DeepAgent
    participant A as ReActAgent
    participant T as Tool
    participant P as Checkpointer
    C->>H: Start task for session
    H->>H: Acquire session guard
    loop Admitted round
        H->>A: Start inner call
        opt Tool requested
            A->>T: Invoke with correlated ID
            T-->>A: Outcome
        end
        A-->>H: Round result
        H->>P: Record phase evidence
        H->>H: Evaluate next round
    end
    H->>H: Release session guard
    H-->>C: Terminal result
```

## Where a run can stop

- **Before the model reads.** A pending cancellation can precede registration of the inner stream. Test that a late reader is closed. See [Cancellation during a streaming agent call](../../specs/core_runtime/S_05_stream-cancellation.md).
- **During a tool call.** Observe tool IDs and outcomes before the terminal stream result. A pending interactive interruption has its own semantics. See [Tool visibility and terminal stream ordering](../../specs/harness/S_05_tools-contract.md) and [ReAct iterations, termination and tool events](../../specs/core_runtime/S_04_react-loop.md).
- **At a phase boundary.** A saved pause and an error result can coexist. Read the cursor separately from the user's result. See [Task rounds, pause and checkpoint evidence](../../specs/harness/S_03_task-loop.md).

The enclosing session guard leaves when the task exits. Destroying the agent also ends its longer-lived resources. See [DeepAgent session admission and shutdown](../../specs/harness/S_02_deep-agent-architecture.md).
