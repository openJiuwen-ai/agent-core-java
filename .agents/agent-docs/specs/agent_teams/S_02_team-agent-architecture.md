---
title: "Role selection and backend ownership"
author: antonjli
id: S_02_team-agent-architecture
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java
  - core/src/main/java/com/openjiuwen/agentteams/factory/TeamFactory.java
  - core/src/main/java/com/openjiuwen/agentteams/tools/TeamBackend.java
  - core/src/main/java/com/openjiuwen/agentteams/schema/team/TeamRole.java
  - core/src/test/java/com/openjiuwen/agentteams/agent/TeamAgentSpecConfigurationCompatibilityTest.java
  - core/src/test/java/com/openjiuwen/agentteams/TeamLifecycleCompatibilityTest.java
---

# Role selection and backend ownership

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java), GitCode, 2026 (code repository).

The Java runtime uses `TeamAgent` for both leader and teammate. The configured `TeamRole` travels into the backend, where other participants can observe the roster and member state.

## Construction boundaries

| Component | Responsibility |
| --- | --- |
| `TeamFactory` | Turn the normalized spec into a configured agent, including initial model selection where configured. |
| `TeamAgent` | Coordinate the role, member context, stream handling, session binding and shutdown. |
| `TeamBackend` | Expose member, message and task operations over the selected storage. |

A predefined roster can list all members before any teammate runs. A ready leader and an unstarted teammate are valid together. Counting database rows therefore overstates the number of live workers.

## Change check

When adding a role-dependent path, trace both the public declaration and the backend's stored role. Verify at least one leader and one teammate. State changes on an individual execution are described by [Member and execution state machines](S_12_schema-data-models.md).

## Implementation and regression checks

[`TeamAgent`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/TeamAgent.java) · [`TeamFactory`](../../../../core/src/main/java/com/openjiuwen/agentteams/factory/TeamFactory.java) · [`TeamBackend`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamBackend.java) · [`TeamRole`](../../../../core/src/main/java/com/openjiuwen/agentteams/schema/team/TeamRole.java)

- [`TeamAgentSpecConfigurationCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/TeamAgentSpecConfigurationCompatibilityTest.java) · `shouldPropagateMemberRoleToBackend`
- [`TeamLifecycleCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/TeamLifecycleCompatibilityTest.java) · `predefinedTeam_leaderStatusIsReady`
- [`TeamLifecycleCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/TeamLifecycleCompatibilityTest.java) · `predefinedTeam_teammateStatusIsUnstarted`
