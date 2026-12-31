---
title: "Model selection and allocator snapshots"
author: antonjli
id: S_11_models-pool-and-allocation
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/agent/ModelAllocators.java
  - core/src/main/java/com/openjiuwen/agentteams/schema/team/ModelPoolEntry.java
  - core/src/main/java/com/openjiuwen/agentteams/factory/TeamFactory.java
  - core/src/test/java/com/openjiuwen/agentteams/agent/ModelAllocatorCompatibilityTest.java
---

# Model selection and allocator snapshots

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/agent/ModelAllocators.java), GitCode, 2026 (code repository).

A pool entry represents a model configuration. The allocation cursor selects an entry for a team participant. Its position has meaning relative to the pool contents used to produce it.

## Selection

| Configuration | Outcome |
| --- | --- |
| Empty pool | No allocator is constructed. |
| Blank strategy or `round_robin` | Rotate through the pool. The selected entry also carries its index within the model-name group. |
| `by_model_name` | Rotate within the requested group. An unknown group has no allocation. The leader needs a model name during factory setup. |
| Unsupported strategy on a populated pool | Reject construction. |

## Snapshot compatibility

On restore, compare the saved pool digest with the current pool. Resume a compatible cursor and reset an incompatible one. When resolving a particular member against the live pool, an invalid index falls back to the first element of the matching group.

Exercise two entries with the same name and different configurations. A name-only assertion cannot detect a cursor that always selects the first configuration.

## Implementation and regression checks

[`ModelAllocators`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/ModelAllocators.java) · [`ModelPoolEntry`](../../../../core/src/main/java/com/openjiuwen/agentteams/schema/team/ModelPoolEntry.java) · [`TeamFactory`](../../../../core/src/main/java/com/openjiuwen/agentteams/factory/TeamFactory.java)

- [`ModelAllocatorCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/ModelAllocatorCompatibilityTest.java) · `allocatorStateShouldResumeAndResetOnPoolDigestChange`
- [`ModelAllocatorCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/ModelAllocatorCompatibilityTest.java) · `resolveMemberModelShouldUseLivePoolAndClampOutOfRangeIndex`
- [`ModelAllocatorCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/agent/ModelAllocatorCompatibilityTest.java) · `teamFactoryShouldRejectByNamePoolWithoutLeaderModelName`
