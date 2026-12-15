---
title: Stopping an active DeepAgent model stream
author: antonjli
id: B_20261119_stream-cancellation
type: B
modules:
- harness
commit: 376a84fb98dce5224a634553708a3ac15d20618e
files:
- core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java
---

# Stopping an active DeepAgent model stream

> Change · openJiuwen contributors, [376a84fb9](https://gitcode.com/openJiuwen/agent-core-java/commit/376a84fb98dce5224a634553708a3ac15d20618e), GitCode, 2026-11-19 (code repository).

A caller may stop one round while the model stream is waiting for input. The cancellation must reach the reader and leave the next round usable. The change touched both the outer [`DeepAgent`](../../../../core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java) and the inner [`ReActAgent`](../../../../core/src/main/java/com/openjiuwen/core/singleagent/agents/ReActAgent.java).

## Regression scenario

Block a model read. Abort that session, check that no partial round is committed as a completed answer and start another call. Repeat with two sessions and verify that aborting one leaves the other active. Follow [Cancellation during a streaming agent call](../../specs/core_runtime/S_05_stream-cancellation.md) for reader registration races.

## Current contract and tests

[DeepAgent session admission and shutdown](../../specs/harness/S_02_deep-agent-architecture.md) · [More history](../../DOCUMENT_HISTORY_INDEX.md)
