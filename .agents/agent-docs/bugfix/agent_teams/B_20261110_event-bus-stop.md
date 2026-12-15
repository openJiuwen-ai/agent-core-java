---
title: Event worker shutdown and restart
author: antonjli
id: B_20261110_event-bus-stop
type: B
modules:
- agent-teams
commit: 3cb4d9f6b54b67513053d7c0c1f1f968cc55c3a5
files:
- core/src/main/java/com/openjiuwen/agentteams/agent/CoordinationManager.java
- core/src/main/java/com/openjiuwen/agentteams/agent/coordination/EventBus.java
- core/src/main/java/com/openjiuwen/agentteams/agent/coordination/CoordinationKernel.java
---

# Event worker shutdown and restart

> Change · openJiuwen contributors, [3cb4d9f6b](https://gitcode.com/openJiuwen/agent-core-java/commit/3cb4d9f6b54b67513053d7c0c1f1f968cc55c3a5), GitCode, 2026-11-10 (code repository).

A stop can be requested inside a callback. Waiting for the same worker to finish from that callback would block its own cleanup. A callback that finishes late also risks overlapping the next dispatch loop.

## Regression scenario

Hold a callback open and request stop from another thread. Check that the worker stays owned until cleanup completes. Exercise the callback-initiated stop separately, then verify that a fresh dispatch loop cannot receive stale events. The relevant lifetime is in [`EventBus`](../../../../core/src/main/java/com/openjiuwen/agentteams/agent/coordination/EventBus.java).

## Current contract and tests

[Coordination, polling and event worker shutdown](../../specs/agent_teams/S_03_coordination-protocol.md) · [More history](../../DOCUMENT_HISTORY_INDEX.md)
