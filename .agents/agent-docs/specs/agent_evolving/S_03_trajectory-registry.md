---
title: "Trajectory windows and snapshot order"
author: antonjli
id: S_03_trajectory-registry
type: S
modules:
  - agent-evolving
files:
  - core/src/main/java/com/openjiuwen/agentevolving/trajectory/TrajectoryBuilder.java
  - core/src/main/java/com/openjiuwen/agentevolving/trajectory/InMemoryTrajectoryRegistry.java
  - core/src/test/java/com/openjiuwen/agentevolving/trajectory/TrajectoryBuilderTest.java
  - core/src/test/java/com/openjiuwen/agentevolving/trajectory/InMemoryTrajectoryRegistryTest.java
---

# Trajectory windows and snapshot order

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentevolving/trajectory/TrajectoryBuilder.java), GitCode, 2026 (code repository).

The builder bounds the steps carried by an individual trajectory. The in-memory registry compares published snapshots and can merge members for a team session.

## Three independent orderings

| Boundary | Evidence |
| --- | --- |
| Builder capacity | Recording three steps with a window of two retains steps two and three in order. |
| Snapshot replacement | A newer recording time wins over a late older snapshot. Equal timestamps use the later publication. |
| Member aggregation | The merged trajectory orders member steps by time and exposes the member count. |

Use two sessions on the same team when exercising clear. The requested session disappears while the other remains queryable. Scope this guarantee to the in-memory registry.

## Implementation and regression checks

[`TrajectoryBuilder`](../../../../core/src/main/java/com/openjiuwen/agentevolving/trajectory/TrajectoryBuilder.java) · [`InMemoryTrajectoryRegistry`](../../../../core/src/main/java/com/openjiuwen/agentevolving/trajectory/InMemoryTrajectoryRegistry.java)

- [`TrajectoryBuilderTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/trajectory/TrajectoryBuilderTest.java) · `recordStepRetainsOnlyRecentWindowWhenMaxStepsSet`
- [`InMemoryTrajectoryRegistryTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/trajectory/InMemoryTrajectoryRegistryTest.java) · `registryUsesLaterPublishOrderForSameTimestamp`
- [`InMemoryTrajectoryRegistryTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/trajectory/InMemoryTrajectoryRegistryTest.java) · `registryKeepsNewerRecordedAtWhenOlderArrivesLater`
- [`InMemoryTrajectoryRegistryTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/trajectory/InMemoryTrajectoryRegistryTest.java) · `registryMergesMembersInTimeOrder`
- [`InMemoryTrajectoryRegistryTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/trajectory/InMemoryTrajectoryRegistryTest.java) · `registryClearSessionRemovesOnlyTargetSession`
