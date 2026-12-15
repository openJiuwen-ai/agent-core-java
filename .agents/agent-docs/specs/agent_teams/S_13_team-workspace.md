---
title: "Workspace locks and history queries"
author: antonjli
id: S_13_team-workspace
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/teamworkspace/TeamWorkspaceManager.java
  - core/src/main/java/com/openjiuwen/agentteams/teamworkspace/WorkspaceFileLock.java
  - core/src/main/java/com/openjiuwen/agentteams/teamworkspace/TeamWorkspaceConfig.java
  - core/src/test/java/com/openjiuwen/agentteams/teamworkspace/TeamWorkspaceCompatibilityTest.java
---

# Workspace locks and history queries

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/teamworkspace/TeamWorkspaceManager.java), GitCode, 2026 (code repository).

The workspace manager creates workspace and artifact directories. Its lock table coordinates callers that send requests to the same manager. The leader handles lock requests from members.

## Lock decisions

- The key is the supplied file path. A second acquire of an unexpired entry is denied, including another acquire from the same holder.
- An expired entry can be replaced. Reading a lock can evict an expired entry.
- Release returns false for a missing lock or a supplied, mismatched holder ID. A null holder skips the identity comparison. Callers that know the holder should pass it.

## Path boundary

Workspace history accepts a relative path constrained to the workspace. Reject traversal and strings that could be interpreted as command options. A valid file path can still have no history. Test the path checks independently from an empty history result.

A lock entry is local to the manager. Other writers must participate in the same protocol for the exclusion to hold.

## Implementation and regression checks

[`TeamWorkspaceManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/teamworkspace/TeamWorkspaceManager.java) · [`WorkspaceFileLock`](../../../../core/src/main/java/com/openjiuwen/agentteams/teamworkspace/WorkspaceFileLock.java) · [`TeamWorkspaceConfig`](../../../../core/src/main/java/com/openjiuwen/agentteams/teamworkspace/TeamWorkspaceConfig.java)

- [`TeamWorkspaceCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/teamworkspace/TeamWorkspaceCompatibilityTest.java) · `managerShouldInitializeWorkspaceAndArtifactDirs`
- [`TeamWorkspaceCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/teamworkspace/TeamWorkspaceCompatibilityTest.java) · `managerShouldHandleLeaderSideDistributedLockRequestsLikePython`
- [`TeamWorkspaceCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/teamworkspace/TeamWorkspaceCompatibilityTest.java) · `historyPathShouldRemainWithinWorkspaceAndRejectOptionStrings`
