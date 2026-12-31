---
title: "Member worktree recovery and cleanup"
author: antonjli
id: S_18_member-worktrees
type: S
modules:
  - agent-teams
files:
  - core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeManager.java
  - core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeCleanup.java
  - core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeRemoteHandler.java
  - core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeSessionState.java
  - core/src/test/java/com/openjiuwen/agentteams/worktree/WorktreeCompatibilityTest.java
---

# Member worktree recovery and cleanup

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeManager.java), GitCode, 2026 (code repository).

A team member's worktree has a session and a filesystem location. Entering a worktree runs creation hooks. Recovery can reconnect a member to an existing persistent session. A remote existence query still has to stay within the allowed root.

## Stale cleanup

| Candidate in the cleanup fixtures | Expected treatment |
| --- | --- |
| Expired, clean, ephemeral, inactive | Eligible for removal. |
| Recent ephemeral or named worktree | Retain. |
| Dirty worktree or current worktree | Retain even when old. |

Exercise these branches in a temporary repository. Inspect the retained paths as well as the count of removals. One removed directory could be the wrong member's checkout. The workspace lock protocol in [Workspace locks and history queries](S_13_team-workspace.md) has a separate scope.

## Implementation and regression checks

[`WorktreeManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeManager.java) · [`WorktreeCleanup`](../../../../core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeCleanup.java) · [`WorktreeRemoteHandler`](../../../../core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeRemoteHandler.java) · [`WorktreeSessionState`](../../../../core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeSessionState.java)

- [`WorktreeCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/worktree/WorktreeCompatibilityTest.java) · `worktreeManagerShouldApplyCreateRailsAroundEnter`
- [`WorktreeCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/worktree/WorktreeCompatibilityTest.java) · `recoverWorktreeForMemberShouldRestoreExistingPersistentSession`
- [`WorktreeCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/worktree/WorktreeCompatibilityTest.java) · `remoteHandlerShouldRejectExistsPathsOutsideAllowedRoot`
- [`WorktreeCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/worktree/WorktreeCompatibilityTest.java) · `cleanupStaleWorktreesShouldRemoveOnlyExpiredCleanEphemeralWorktrees`
- [`WorktreeCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/agentteams/worktree/WorktreeCompatibilityTest.java) · `cleanupStaleWorktreesShouldSkipDirtyAndCurrentWorktrees`
