---
title: "Runner configuration and resource ownership"
author: antonjli
id: S_03_runner-lifecycle
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/runner/Runner.java
  - core/src/main/java/com/openjiuwen/core/runner/RunnerConfig.java
  - core/src/main/java/com/openjiuwen/core/session/checkpointer/CheckpointerFactory.java
  - core/src/test/java/com/openjiuwen/core/runner/RunnerGlobalConfigClinitTest.java
  - core/src/test/java/com/openjiuwen/core/runner/RunnerTest.java
---

# Runner configuration and resource ownership

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/runner/Runner.java), GitCode, 2026 (code repository).

The static Runner facade coordinates a shared runtime. Startup can create a checkpointer from the effective configuration, or the default checkpointer may already belong to the application.

## Configuration order

1. A caller may install a global `RunnerConfig` before the first active use of `Runner`. Initializing the facade preserves that selection.
2. If startup creates a checkpointer, the runner owns its cleanup. Startup failure must close that instance and restore the in-memory fallback.
3. On normal stop, runner-owned resource reset completes before the returned future signals completion. An application-installed default retains its original owner.

## Review case

Exercise class initialization in a fresh JVM or an isolated class loader. A test that has already touched `Runner.resourceMgr` has already selected an initialization order. For a persistence change, check creation, failed startup, normal stop and external ownership separately.

Related contracts cover [Agent identity and resource lookup](S_01_runtime-data-compatibility.md) and [Redis checkpoint configuration and ownership](../extensions/S_01_redis-checkpointer.md).

## Implementation and regression checks

[`Runner`](../../../../core/src/main/java/com/openjiuwen/core/runner/Runner.java) · [`RunnerConfig`](../../../../core/src/main/java/com/openjiuwen/core/runner/RunnerConfig.java) · [`CheckpointerFactory`](../../../../core/src/main/java/com/openjiuwen/core/session/checkpointer/CheckpointerFactory.java)

- [`RunnerGlobalConfigClinitTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/RunnerGlobalConfigClinitTest.java) · `runnerStaticInitKeepsPresetGlobalConfig`
- [`RunnerTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/RunnerTest.java) · `startFailureClosesCheckpointerCreatedFromConfigAndFallsBackToInMemory`
- [`RunnerTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/RunnerTest.java) · `stopDoesNotCloseDefaultInstalledOutsideRunnerConfig`
