---
title: Team member worktrees
author: antonjli
id: F_20260919_member-worktrees
type: F
modules:
- agent-teams
commit: 02130f2141f964760bd8523f235d605bc76a1f2a
files:
- core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeManager.java
- core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeCleanup.java
- core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeRemoteHandler.java
- core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeSessionState.java
---

# Team member worktrees

> Change · openJiuwen contributors, [02130f214](https://gitcode.com/openJiuwen/agent-core-java/commit/02130f2141f964760bd8523f235d605bc76a1f2a), GitCode, 2026-09-19 (code repository).

The team migration included worktree management under `com.openjiuwen.agentteams`. This record tracks the path in that migration. It does not date the original idea or every later cleanup rule.

## What a maintainer should check

A member can have a workspace tied to a worktree session. Recovery needs to identify a retained checkout. Stale cleanup needs enough information to leave current, named and modified worktrees intact.

Trace [`WorktreeManager`](../../../../core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeManager.java) together with [`WorktreeCleanup`](../../../../core/src/main/java/com/openjiuwen/agentteams/worktree/WorktreeCleanup.java). Exercise cleanup in a temporary repository and verify the contents of the surviving paths.

## Current contract and tests

[Member worktree recovery and cleanup](../../specs/agent_teams/S_18_member-worktrees.md) · [More history](../../DOCUMENT_HISTORY_INDEX.md)
