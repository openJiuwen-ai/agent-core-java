---
title: "Context identity and overflow recovery"
author: antonjli
id: S_06_context-recovery
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/context/ContextEngine.java
  - core/src/main/java/com/openjiuwen/core/context/ContextOverflowErrorMatcher.java
  - core/src/test/java/com/openjiuwen/core/context/ContextEngineTest.java
---

# Context identity and overflow recovery

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/context/ContextEngine.java), GitCode, 2026 (code repository).

A context ID is meaningful inside its session. Repeating a context ID in a second session must produce independent history. A cache hit in the first session can reuse the live context.

## Processor alignment

A request that omits processor declarations keeps existing processors. An explicit declaration can realign the cached context, including the offload service. Saving contexts writes the corresponding session state so a later creation can reload it.

## Deciding whether to retry a model call

`recoverFromModelException` checks the overflow condition and whether stream output has already escaped. A partially emitted response is ineligible for transparent replay. For an eligible failure, the engine tries compression once and compares the estimated context footprint before and after the attempt.

A processor notification alone is insufficient. If the footprint stays equal or grows, recovery reports failure. A retrying caller can use the boolean outcome without guessing from event counts. Model retries and tool events meet in [ReAct iterations, termination and tool events](S_04_react-loop.md).

## Implementation and regression checks

[`ContextEngine`](../../../../core/src/main/java/com/openjiuwen/core/context/ContextEngine.java) · [`ContextOverflowErrorMatcher`](../../../../core/src/main/java/com/openjiuwen/core/context/ContextOverflowErrorMatcher.java)

- [`ContextEngineTest`](../../../../core/src/test/java/com/openjiuwen/core/context/ContextEngineTest.java) · `createContextReusesExistingPerSessionAndKeepsSessionsIsolated`
- [`ContextEngineTest`](../../../../core/src/test/java/com/openjiuwen/core/context/ContextEngineTest.java) · `recoverFromModelExceptionReturnsFalseWhenProcessorEventDoesNotShrinkContext`
- [`ContextEngineTest`](../../../../core/src/test/java/com/openjiuwen/core/context/ContextEngineTest.java) · `recoverFromModelExceptionSkipsPartialStream`
