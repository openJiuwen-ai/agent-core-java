---
title: "System operation cards and execution modes"
author: antonjli
id: S_10_system-operations
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/sysop/SysOperation.java
  - core/src/main/java/com/openjiuwen/core/sysop/SysOperationCard.java
  - core/src/main/java/com/openjiuwen/core/sysop/SysOperationToolAdapter.java
  - core/src/test/java/com/openjiuwen/core/sysop/SysOperationCardTest.java
  - core/src/test/java/com/openjiuwen/core/sysop/SysOperationTest.java
---

# System operation cards and execution modes

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/sysop/SysOperation.java), GitCode, 2026 (code repository).

A system operation card describes the operation ID, mode and tool surface. A runtime `SysOperation` resolves the operations used for file, shell and code execution. A generated tool ID must be interpreted together with the operation that provided it.

## Construction and dispatch

- Choose the execution mode when constructing the operation. Validate the mode before advertising tools to the agent.
- Sandbox construction requires launcher configuration and a sandbox type. Missing either input is a construction error. Check that failure before attempting tool invocation.
- The card exposes operation-specific proxies. A tool adapter presents an operation to the tool system, where the runtime binding still determines what executes it.

## Boundary to Harness

A workspace path and an execution mode serve different purposes. A Harness factory can restrict local operations to the working directory, while sandbox initialization has its own provider requirements. Check both the advertised card and the effective operation when debugging a path exception. See [DeepAgent construction and resource ownership](../harness/S_01_public-api-and-construction.md).

## Implementation and regression checks

[`SysOperation`](../../../../core/src/main/java/com/openjiuwen/core/sysop/SysOperation.java) · [`SysOperationCard`](../../../../core/src/main/java/com/openjiuwen/core/sysop/SysOperationCard.java) · [`SysOperationToolAdapter`](../../../../core/src/main/java/com/openjiuwen/core/sysop/SysOperationToolAdapter.java)

- [`SysOperationCardTest`](../../../../core/src/test/java/com/openjiuwen/core/sysop/SysOperationCardTest.java) · `testGenerateToolId`
- [`SysOperationTest`](../../../../core/src/test/java/com/openjiuwen/core/sysop/SysOperationTest.java) · `testSandboxModeRequiresLauncherConfig`
- [`SysOperationTest`](../../../../core/src/test/java/com/openjiuwen/core/sysop/SysOperationTest.java) · `testSandboxModeRequiresSandboxType`
