---
title: "Plan submission and the approval handoff"
author: antonjli
id: S_17_team-plan
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/tools/TeamTaskManager.java
  - core/src/main/java/com/openjiuwen/agentteams/tools/TeamTools.java
  - core/src/main/java/com/openjiuwen/agentteams/tools/TeamTask.java
  - core/src/test/java/com/openjiuwen/agentteams/tools/SubmitPlanToolCompatibilityTest.java
---

# Plan submission and the approval handoff

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/tools/TeamTaskManager.java), GitCode, 2026 (code repository).

A member in plan mode can propose work through `submit_plan`. The tool surface depends on the member's mode. A plan handed to another participant must remain retrievable through the task manager.

## Review sequence

1. Build the available tools for both a plan-mode member and a build-mode member. Check the tool name, required input fields and audience together.
2. Submit through the tool and inspect the persisted plan record. The record is the handoff between submission and the next participant.
3. Claim the task and approve the stored plan. Resolve the decision using the recorded task identity so that the response can be associated with the correct request.

## Failure boundary

An exposed tool does not establish a valid submission. `TeamTaskManager` validates the submission and approval separately. A missing plan record or an invalid approval target needs to be handled at the decision boundary. See [Task dependencies, claims and persistence failures](S_08_team-tools-contract.md) for the task lifecycle underneath it.

## Implementation and regression checks

[`TeamTaskManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamTaskManager.java) · [`TeamTools`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamTools.java) · [`TeamTask`](../../../../core/src/main/java/com/openjiuwen/agentteams/tools/TeamTask.java)

- [`SubmitPlanToolCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/tools/SubmitPlanToolCompatibilityTest.java) · `factoryShouldExposeSubmitPlanOnlyToPlanModeMembersWithPythonSchema`
- [`SubmitPlanToolCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/tools/SubmitPlanToolCompatibilityTest.java) · `toolsShouldSubmitPersistClaimAndApprovePlan`
