---
title: "Named team activation and round finalization"
author: antonjli
id: S_06_runtime-pool-dispatch
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/runtime/TeamRuntimeManager.java
  - core/src/main/java/com/openjiuwen/core/runner/Runner.java
  - core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java
  - core/src/test/java/com/openjiuwen/agentteams/runtime/TeamRuntimeManagerTest.java
---

# Named team activation and round finalization

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/runtime/TeamRuntimeManager.java), GitCode, 2026 (code repository).

`TeamRuntimeManager` serializes registry changes under its runtime lock. The key is the team name. The active entry holds the concrete agent, session ID and runtime state. The manager requires nonblank names and session IDs.

## Activation decision

| Existing entry | Input | Result |
| --- | --- | --- |
| Missing | Spec, facade or agent | Create and bind an active entry. A name alone fails lookup. |
| Active | Same team name, any session | Reject a concurrent activation before evaluating a session switch. |
| Paused | Same session | Reactivate the existing agent, including a lookup by name. |
| Paused | Different session with a spec or facade | Stop the old runtime, create a replacement and bind the new session. |
| Paused | Different session with only a name or bare `TeamAgent` | Reject the switch. Use a rebuildable declaration. |

## Finalization and stale callbacks

`finalizeRound` compares both agent identity and session ID against the current entry. A late callback for a replaced agent is ignored. A matching persistent entry pauses. A matching temporary entry stops and is removed.

There is a subtle failure boundary on a session switch. A name-only request fails before the stop, while a bare agent can fail in replacement creation **after** stopping the old runtime. Do not assume that a failed rebuild restored the old runtime. This registry manages named teams. Single-agent providers follow [Agent identity and resource lookup](../core_runtime/S_01_runtime-data-compatibility.md).

## Implementation and regression checks

[`TeamRuntimeManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/runtime/TeamRuntimeManager.java) · [`Runner`](../../../../core/src/main/java/com/openjiuwen/core/runner/Runner.java) · [`TeamAgent`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java)

- [`TeamRuntimeManagerTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/runtime/TeamRuntimeManagerTest.java) · `persistentTeamShouldResumeByNameOnSameSession`
- [`TeamRuntimeManagerTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/runtime/TeamRuntimeManagerTest.java) · `temporaryTeamShouldBeRemovedAfterRound`
- [`TeamRuntimeManagerTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/runtime/TeamRuntimeManagerTest.java) · `suppliedSpecShouldRebuildPausedTeamForNewSession`
