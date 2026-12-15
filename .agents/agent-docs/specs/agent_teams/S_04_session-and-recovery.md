---
title: "Team identity, session rebinding and recovery"
author: antonjli
id: S_04_session-and-recovery
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java
  - core/src/main/java/com/openjiuwen/agentteams/agent/SessionManager.java
  - core/src/main/java/com/openjiuwen/agentteams/agent/RecoveryManager.java
  - core/src/test/java/com/openjiuwen/agentteams/TeamAgentSessionRecoveryCompatibilityTest.java
---

# Team identity, session rebinding and recovery

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java), GitCode, 2026 (code repository).

A persistent team has a team identity, a currently bound session and a set of member runtimes. A reference to one of these does not establish the state of the other two.

## Recovery paths

| Entry point or operation | Observable effect |
| --- | --- |
| `resumeForNewSession` on a persistent agent | Move the session binding while retaining team identity. |
| `recoverForExistingSession` | Rebind the existing session with its recovery behavior. |
| Restore a team snapshot | Recover the recorded session ID, leader inbox and messages. |
| Select members for restart | Exclude the leader and shut-down teammates. Track the eligible live members and their previous state. |

The session manager updates the spawn context when it binds or releases a session. Rebinding must release the previous binding. Leader configuration and model allocation progress are also persisted to the session.

## Scope of a restart

Test a leader with one live and one shut-down teammate. A persisted roster alone cannot tell a recovery routine to launch every entry. For the separate Runner decision to replace a paused team, see [Named team activation and round finalization](S_06_runtime-pool-dispatch.md).

## Implementation and regression checks

[`TeamAgent`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java) · [`SessionManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/SessionManager.java) · [`RecoveryManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/RecoveryManager.java)

- [`TeamAgentSessionRecoveryCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/TeamAgentSessionRecoveryCompatibilityTest.java) · `resumePersistentTeamShouldSetSessionIdWithoutChangingTeamId`
- [`TeamAgentSessionRecoveryCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/TeamAgentSessionRecoveryCompatibilityTest.java) · `recoveryManagerShouldCollectOnlyLiveNonLeaderNonShutdownTeammates`
- [`TeamAgentSessionRecoveryCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/TeamAgentSessionRecoveryCompatibilityTest.java) · `recoverAgentTeamShouldRestoreSessionIdLeaderInboxAndMessages`
