---
title: "Agent identity and resource lookup"
author: antonjli
id: S_01_runtime-data-compatibility
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/runner/Runner.java
  - core/src/main/java/com/openjiuwen/core/runner/resourcemanager/ResourceMgr.java
  - core/src/main/java/com/openjiuwen/core/runner/resourcemanager/AgentManager.java
  - core/src/main/java/com/openjiuwen/core/runner/resourcemanager/AbstractManager.java
  - core/src/test/java/com/openjiuwen/core/runner/resourcemanager/AgentManagerTest.java
---

# Agent identity and resource lookup

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/runner/Runner.java), GitCode, 2026 (code repository).

A resource ID locates a provider. A caller that needs instance affinity must also know what that provider returns. The registry key alone cannot establish that two requests run on the same Java object.

## Local lookup

| Operation | Observable result |
| --- | --- |
| Register a supplier for a fresh ID | The manager stores the supplier. Construction can be deferred until lookup. |
| Register an occupied ID again through `AgentManager.addAgent` | The existing provider keeps its slot. The duplicate call raises `IllegalArgumentException`. |
| Resolve an ID | `AbstractManager.getResource` calls the provider. A returned stage is flattened, and a direct value is exposed through a completed stage. |
| Remove a local provider | The manager returns the provider. A subsequent local lookup of the missing key completes with `null`. |

## Ownership

`Runner.resourceMgr` belongs to the process. A supplier capturing one instance can return it repeatedly, while a constructor reference can produce another object on each lookup. Give tests a unique resource ID and remove their own registrations in teardown. A session ID controls execution state separately from this lookup.

See [Runner configuration and resource ownership](S_03_runner-lifecycle.md) for configured resources and [Named team activation and round finalization](../agent_teams/S_06_runtime-pool-dispatch.md) for named team activations.

## Implementation and regression checks

[`Runner`](../../../../core/src/main/java/com/openjiuwen/core/runner/Runner.java) · [`ResourceMgr`](../../../../core/src/main/java/com/openjiuwen/core/runner/resourcemanager/ResourceMgr.java) · [`AgentManager`](../../../../core/src/main/java/com/openjiuwen/core/runner/resourcemanager/AgentManager.java) · [`AbstractManager`](../../../../core/src/main/java/com/openjiuwen/core/runner/resourcemanager/AbstractManager.java)

- [`AgentManagerTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/resourcemanager/AgentManagerTest.java) · `localProviderIsResolvedLazilyByAgentId`
- [`AgentManagerTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/resourcemanager/AgentManagerTest.java) · `duplicateLocalProviderIsRejectedByAbstractManager`
- [`AgentManagerTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/resourcemanager/AgentManagerTest.java) · `removeAgentUnregistersLocalProviderWhenNotDistributed`
