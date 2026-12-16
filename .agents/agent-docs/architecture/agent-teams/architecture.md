# One named team across rounds

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

The Runner's [`TeamRuntimeManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/runtime/TeamRuntimeManager.java) keeps a live entry per team name under a lock. The diagram follows the registry for one name. The internal members can run work while the entry is active.

```mermaid
stateDiagram-v2
    [*] --> Active: create from declaration or agent
    Active --> Active: reject overlapping activation
    Active --> Paused: finalize persistent round
    Active --> [*]: finalize temporary round
    Paused --> Active: resume same session
    Paused --> Active: rebuild from declaration for new session
    Paused --> [*]: destroy team
```

## A delayed finalizer

Imagine session A has paused. Session B starts from a fresh declaration under the same name. Finalizing the old activation again must leave B alone. The implementation compares the stored agent object and session ID with the activation before performing cleanup.

Switching sessions needs a rebuildable declaration. The [activation decision table](../../specs/agent_teams/S_06_runtime-pool-dispatch.md) distinguishes a missing name from a failure during replacement. A failed switch can occur after the previous runtime has stopped.

## Inside an active round

1. [Model allocation](../../specs/agent_teams/S_11_models-pool-and-allocation.md) selects configurations. Member creation and executor submission have their own [failure handling](../../specs/agent_teams/S_05_member-spawn-and-stream.md).
2. The backend stores [tasks and claims](../../specs/agent_teams/S_08_team-tools-contract.md). The coordinator drives [polling and event dispatch](../../specs/agent_teams/S_03_coordination-protocol.md).
3. A [persistent recovery](../../specs/agent_teams/S_04_session-and-recovery.md) may retain team identity across a session change. Test the session binding as well as the roster.
