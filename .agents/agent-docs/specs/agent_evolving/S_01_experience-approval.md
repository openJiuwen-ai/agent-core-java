---
title: "Experience approval and partial retry"
author: antonjli
id: S_01_experience-approval
type: S
modules:
  - agent-evolving
files:
  - core/src/main/java/com/openjiuwen/agentevolving/experience/ExperienceManager.java
  - core/src/main/java/com/openjiuwen/agentevolving/experience/ExperienceApprovalRequest.java
  - core/src/main/java/com/openjiuwen/agentevolving/experience/OnlineEvolutionOrchestrator.java
  - core/src/test/java/com/openjiuwen/agentevolving/experience/ExperienceManagerTest.java
  - core/src/test/java/com/openjiuwen/agentevolving/experience/OnlineEvolutionOrchestratorTest.java
---

# Experience approval and partial retry

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentevolving/experience/ExperienceManager.java), GitCode, 2026 (code repository).

`OnlineEvolutionOrchestrator` can generate records and stage an approval request. The host can also select automatic approval. Generation alone cannot establish that storage succeeded.

## Follow a request ID

1. Staging associates a snapshot of proposed records with the request. Approving a subset applies the selected IDs and rejects the rest. Rejection discards the snapshot.
2. In the two-record failure fixture, the first write succeeds. The result reports one applied and one pending. The saved snapshot contains only record two.
3. Retrying the request applies the remaining record, reports zero pending and clears the snapshot. Replaying the initial list would duplicate earlier work.

Check persistence failures on the automatic path too. A caller needs the failure outcome to decide whether another attempt is appropriate. See [Evolution log and projected skill content](S_02_evolution-store.md) for failures within a single record.

## Implementation and regression checks

[`ExperienceManager`](../../../../core/src/main/java/com/openjiuwen/agentevolving/experience/ExperienceManager.java) · [`ExperienceApprovalRequest`](../../../../core/src/main/java/com/openjiuwen/agentevolving/experience/ExperienceApprovalRequest.java) · [`OnlineEvolutionOrchestrator`](../../../../core/src/main/java/com/openjiuwen/agentevolving/experience/OnlineEvolutionOrchestrator.java)

- [`ExperienceManagerTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/experience/ExperienceManagerTest.java) · `approveRequestAppliesOnlyApprovedIdsAndRejectsRest`
- [`ExperienceManagerTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/experience/ExperienceManagerTest.java) · `approveFailureRetainsUnwrittenTailAndRetryPersistsIt`
- [`ExperienceManagerTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/experience/ExperienceManagerTest.java) · `rejectRequestDiscardsSnapshot`
- [`OnlineEvolutionOrchestratorTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/experience/OnlineEvolutionOrchestratorTest.java) · `evolveReturnsStagedResultWhenRecordsAreGenerated`
- [`OnlineEvolutionOrchestratorTest`](../../../../core/src/test/java/com/openjiuwen/agentevolving/experience/OnlineEvolutionOrchestratorTest.java) · `evolveReturnsPersistenceFailedWhenAutoApprovalApplyFails`
