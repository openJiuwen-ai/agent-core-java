---
title: Runner initialization and preset configuration
author: antonjli
id: B_20261208_runner-config
type: B
modules:
- core-runtime
commit: e4ec6c04e021b905c930173d7ab7a9c6577f6541
files:
- core/src/main/java/com/openjiuwen/core/runner/Runner.java
- core/src/main/java/com/openjiuwen/core/runner/RunnerConfig.java
- core/src/main/java/com/openjiuwen/core/session/checkpointer/CheckpointerFactory.java
---

# Runner initialization and preset configuration

> Change · openJiuwen contributors, [e4ec6c04e](https://gitcode.com/openJiuwen/agent-core-java/commit/e4ec6c04e021b905c930173d7ab7a9c6577f6541), GitCode, 2026-12-08 (code repository).

An application could set its global configuration before first loading [`Runner`](../../../../core/src/main/java/com/openjiuwen/core/runner/Runner.java) and subsequently see the in-memory checkpointer instead of its selected backend. The fix preserves the preset configuration during static initialization.

## Regression scenario

Set the configuration before the first active reference to the facade. Verify which object the Runner uses after initialization. Run the initialization check in isolation because an already initialized class hides the ordering. Use [Redis checkpoint configuration and ownership](../../specs/extensions/S_01_redis-checkpointer.md) to investigate provider construction once selection is correct.

## Current contract and tests

[Runner configuration and resource ownership](../../specs/core_runtime/S_03_runner-lifecycle.md) · [More history](../../DOCUMENT_HISTORY_INDEX.md)
