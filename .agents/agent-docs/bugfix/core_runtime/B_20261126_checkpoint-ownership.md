---
title: Checkpoint recovery ownership
author: antonjli
id: B_20261126_checkpoint-ownership
type: B
modules:
- core-runtime
commit: 389b70aa4244a5796de6adb56757de4f332f421b
files:
- core/src/main/java/com/openjiuwen/core/session/checkpointer/step/StepCursor.java
- core/src/main/java/com/openjiuwen/core/session/checkpointer/step/StepCheckpointRecoveryService.java
- core/src/main/java/com/openjiuwen/core/session/checkpointer/Checkpointer.java
---

# Checkpoint recovery ownership

> Change · openJiuwen contributors, [389b70aa4](https://gitcode.com/openJiuwen/agent-core-java/commit/389b70aa4244a5796de6adb56757de4f332f421b), GitCode, 2026-11-26 (code repository).

Two owners can legitimately have the same cursor sequence. A sequence-only deduplication key would let one recovery suppress the other.

## Regression scenario

Prepare equal sequence numbers for two sessions and vary the agent identity independently. Run recovery and then replay one cursor. Inspect the owner fields used by [`StepCheckpointRecoveryService`](../../../../core/src/main/java/com/openjiuwen/core/session/checkpointer/step/StepCheckpointRecoveryService.java) before changing the filter. Startup recovery should also leave a deliberately paused cursor for an explicit resume.

## Current contract and tests

[Step ownership, pause and recovery](../../specs/core_runtime/S_02_session-step-checkpoints.md) · [More history](../../DOCUMENT_HISTORY_INDEX.md)
