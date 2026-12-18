---
title: "Team declarations and lazy construction"
author: antonjli
id: S_01_public-api-and-spec-flow
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/LeaderTeammateAgentTeam.java
  - core/src/main/java/com/openjiuwen/agentteams/schema/blueprint/TeamAgentSpec.java
  - core/src/main/java/com/openjiuwen/agentteams/factory/TeamFactory.java
  - core/src/test/java/com/openjiuwen/agentteams/LeaderTeammateAgentTeamTest.java
  - core/src/test/java/com/openjiuwen/agentteams/TeamAgentCompatibilityTest.java
  - core/src/test/java/com/openjiuwen/agentteams/agent/TeamTransportAssemblyTest.java
---

# Team declarations and lazy construction

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/LeaderTeammateAgentTeam.java), GitCode, 2026 (code repository).

`LeaderTeammateAgentTeam` exposes a declaration through `spec()` and a materialized runtime through `agent()`. Inspecting a declaration and starting a team have different resource costs.

## From declaration to instance

1. Build a declaration with the public builder or adapt a `TeamAgentSpec`. The spec build path copies the member and model-pool lists, resolves transport defaults, validates the roster and checks human participation.
2. A missing leader is supplied during normalization. Blank names, duplicate names and invalid uses of reserved identities are rejected. A human member requires the corresponding enablement.
3. The facade can build the runtime explicitly. A first stream can also materialize it on demand, and later calls on the same facade reuse the built agent.

## Ownership boundary

A copied transport configuration prevents later edits to the caller's endpoint object from silently changing the declaration. List copies alone give no deep-copy guarantee for every nested member object.

A facade's cached instance and the Runner's named entry have separate lifetimes. See [Named team activation and round finalization](S_06_runtime-pool-dispatch.md) before switching sessions.

## Implementation and regression checks

[`LeaderTeammateAgentTeam`](../../../../core/src/main/java/com/openjiuwen/agentteams/LeaderTeammateAgentTeam.java) · [`TeamAgentSpec`](../../../../core/src/main/java/com/openjiuwen/agentteams/schema/blueprint/TeamAgentSpec.java) · [`TeamFactory`](../../../../core/src/main/java/com/openjiuwen/agentteams/factory/TeamFactory.java)

- [`LeaderTeammateAgentTeamTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/LeaderTeammateAgentTeamTest.java) · `streamShouldLazilyBuildAndReuseRuntimeAgent`
- [`TeamAgentCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/TeamAgentCompatibilityTest.java) · `specShouldInjectDefaultLeaderWhenMissing`
- [`TeamTransportAssemblyTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/TeamTransportAssemblyTest.java) · `publicBuilderInfersBackendAndCopiesTransportConfiguration`
