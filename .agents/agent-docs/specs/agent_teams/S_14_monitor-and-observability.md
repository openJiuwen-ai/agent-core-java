---
title: "Team queries, events and trace lifetime"
author: antonjli
id: S_14_monitor-and-observability
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/monitor/TeamMonitor.java
  - core/src/main/java/com/openjiuwen/agentteams/monitor/MonitorEvent.java
  - core/src/main/java/com/openjiuwen/agentteams/observability/ObservabilityRail.java
  - core/src/test/java/com/openjiuwen/agentteams/monitor/MonitorCompatibilityTest.java
  - core/src/test/java/com/openjiuwen/agentteams/observability/ObservabilityRailTest.java
---

# Team queries, events and trace lifetime

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/monitor/TeamMonitor.java), GitCode, 2026 (code repository).

The monitor reads team state through the leader's backend and receives change events. The observability rail records the lifetime of individual agent iterations under a team trace.

## Two views of a run

Use a monitor query for the current member, task or message state. A stream of monitor events can describe transitions between queries. Public event flattening is limited to the supported team, member, task and message families.

A teammate cannot be substituted for the leader when creating a team monitor. Member status and execution changes must be observable separately. An error in a round is recorded against the affected span.

## Lifetime check

Finishing a rail iteration closes its own span. The team span stays open for subsequent activity until its owner ends it. Run two team executions and verify they produce separate traces. For a missing transition, compare the backend state, monitor event and iteration span before changing the coordinator.

## Implementation and regression checks

[`TeamMonitor`](../../../../core/src/main/java/com/openjiuwen/agentteams/monitor/TeamMonitor.java) · [`MonitorEvent`](../../../../core/src/main/java/com/openjiuwen/agentteams/monitor/MonitorEvent.java) · [`ObservabilityRail`](../../../../core/src/main/java/com/openjiuwen/agentteams/observability/ObservabilityRail.java)

- [`MonitorCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/monitor/MonitorCompatibilityTest.java) · `createMonitorShouldRequireLeaderTeamAgentLikePythonFactory`
- [`MonitorCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/monitor/MonitorCompatibilityTest.java) · `monitorShouldReceiveMemberStatusAndExecutionChangesFromBackendLikePythonMemberUpdates`
- [`ObservabilityRailTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/observability/ObservabilityRailTest.java) · `test_team_span_survives_after_rail_iteration`
