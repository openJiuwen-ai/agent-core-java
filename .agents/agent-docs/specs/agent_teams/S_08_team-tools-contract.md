---
title: "Task dependencies, claims and persistence failures"
author: antonjli
id: S_08_team-tools-contract
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/tools/TeamBackend.java
  - core/src/main/java/com/openjiuwen/agentteams/tools/TeamTaskManager.java
  - core/src/main/java/com/openjiuwen/agentteams/tools/TeamTask.java
  - core/src/main/java/com/openjiuwen/agentteams/tools/TeamMessageManager.java
  - core/src/test/java/com/openjiuwen/agentteams/tools/TeamToolsCompatibilityTest.java
  - core/src/test/java/com/openjiuwen/agentteams/tools/TeamTaskManagerPersistenceCompatibilityTest.java
---

# Task dependencies, claims and persistence failures

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/tools/TeamBackend.java), GitCode, 2026 (code repository).

The task manager coordinates the database record, assignee and dependency graph. A subscriber seeing a task-created event needs a record it can actually claim or inspect.

## Creation and publication

1. Persist the new task. If creation includes an assignee, validate and persist the assignment.
2. If persisting the assignee fails after creating the row, remove the partial task before propagating the failure.
3. Publish the created task after the required storage operations have succeeded.

## Independent state

Dependencies determine whether a task is blocked or available. Reject a dependency cycle and refresh the affected status after an allowed change. Completing a prerequisite can make another task claimable. A member claim has a separate validation step.

Message delivery has its own per-recipient state. One recipient reading a broadcast cannot mark it read for all other members. Verify both recipients before and after the first read.

Plan approval adds a second handoff to this model. See [Plan submission and the approval handoff](S_17_team-plan.md).

## Implementation and regression checks

[`TeamBackend`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamBackend.java) · [`TeamTaskManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamTaskManager.java) · [`TeamTask`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamTask.java) · [`TeamMessageManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamMessageManager.java)

- [`TeamToolsCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/tools/TeamToolsCompatibilityTest.java) · `taskManagerShouldAddDependenciesRejectCyclesAndRefreshStatus`
- [`TeamTaskManagerPersistenceCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/tools/TeamTaskManagerPersistenceCompatibilityTest.java) · `failedAssigneePersistenceShouldRemoveCreatedTask`
- [`TeamToolsCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/tools/TeamToolsCompatibilityTest.java) · `broadcastReadStatusShouldBeTrackedPerMember`
