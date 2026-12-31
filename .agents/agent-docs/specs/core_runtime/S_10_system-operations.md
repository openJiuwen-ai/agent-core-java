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
  - core/src/main/java/com/openjiuwen/harness/rails/SysOperationRail.java
  - core/src/test/java/com/openjiuwen/harness/rails/SysOperationRailSandboxRoutingTest.java
  - core/src/main/java/com/openjiuwen/extensions/sys_operation/sandbox/providers/JiuwenBoxProviderSupport.java
  - core/src/test/java/com/openjiuwen/extensions/sys_operation/sandbox/providers/JiuwenBoxProvidersTest.java
  - core/src/main/java/com/openjiuwen/core/runner/resourcemanager/SysOperationManager.java
  - core/src/main/java/com/openjiuwen/core/runner/resourcemanager/ResourceMgr.java
  - core/src/main/java/com/openjiuwen/core/sysop/sandbox/gateway/SandboxGateway.java
  - core/src/test/java/com/openjiuwen/core/runner/resourcemanager/SysOperationManagerTest.java
  - core/src/test/java/com/openjiuwen/core/runner/resourcemanager/ResourceMgrTest.java
  - core/src/test/java/com/openjiuwen/core/sysop/sandbox/gateway/SandboxGatewayConcurrencyRaceTest.java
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

When a DeepAgent is configured with a `SANDBOX` `SysOperation`, `SysOperationRail` keeps the builtin command and file tools (`bash`, `write_file`, `edit_file`, `glob`, `list_files`, `grep`, `read_file`, and Windows `powershell`) but routes those calls through the sandbox filesystem and shell. A skill sandbox, when active, takes precedence. Sandbox failures stay in the sandbox path and do not fall back to the host. Local mode keeps the previous host workspace tools.

JiuwenBox create requests forward the configured `sandbox_runtime` or `api_sandbox_runtime` after trim and lowercase. A configured value of `bwrap` is sent as `bwrap`. The server stores that runtime as `process`; clients do not rewrite the create field to `process`.

When a JiuwenBox shell, filesystem, or code call fails, the operation result keeps a non-empty `reason`. The provider uses the first non-blank exception message in the cause chain. If the JVM leaves that message empty, a connection failure is reported as `sandbox service connection failed`; any other empty failure falls back to the exception text or `sandbox operation failed`.

Sandbox system-operation registration keeps one owner per isolation-key template. Concurrent `SysOperationManager.addSysOperation` calls with the same template accept one operation and reject the rest. `getSysOperation` stays a lock-free lookup and does not take the registration lock. `ResourceMgr.addSysOperation` uses the same uniqueness rule. Concurrent first use of one sandbox isolation key installs a single provider for each operation type; later calls reuse the cached provider.

## Implementation and regression checks

[`SysOperation`](../../../../core/src/main/java/com/openjiuwen/core/sysop/SysOperation.java) · [`SysOperationCard`](../../../../core/src/main/java/com/openjiuwen/core/sysop/SysOperationCard.java) · [`SysOperationToolAdapter`](../../../../core/src/main/java/com/openjiuwen/core/sysop/SysOperationToolAdapter.java)

- [`SysOperationCardTest`](../../../../core/src/test/java/com/openjiuwen/core/sysop/SysOperationCardTest.java) · `testGenerateToolId`
- [`SysOperationTest`](../../../../core/src/test/java/com/openjiuwen/core/sysop/SysOperationTest.java) · `testSandboxModeRequiresLauncherConfig`
- [`SysOperationTest`](../../../../core/src/test/java/com/openjiuwen/core/sysop/SysOperationTest.java) · `testSandboxModeRequiresSandboxType`
- [`SysOperationRailSandboxRoutingTest`](../../../../core/src/test/java/com/openjiuwen/harness/rails/SysOperationRailSandboxRoutingTest.java) · `sandboxModeWriteFileDoesNotTouchHost`
- [`JiuwenBoxProvidersTest`](../../../../core/src/test/java/com/openjiuwen/extensions/sys_operation/sandbox/providers/JiuwenBoxProvidersTest.java) · `runtimePassthrough_bwrap`
- [`JiuwenBoxProvidersTest`](../../../../core/src/test/java/com/openjiuwen/extensions/sys_operation/sandbox/providers/JiuwenBoxProvidersTest.java) · `stoppedServer_executeCmdReadAndCode_keepNonEmptyConnectionReason`
- [`SysOperationManagerTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/resourcemanager/SysOperationManagerTest.java) · `concurrentSameIsolationKeyKeepsSingleOwner`
- [`SysOperationManagerTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/resourcemanager/SysOperationManagerTest.java) · `concurrentDistinctIsolationKeysAllRegister`
- [`ResourceMgrTest`](../../../../core/src/test/java/com/openjiuwen/core/runner/resourcemanager/ResourceMgrTest.java) · `concurrentSandboxCardsWithSameIsolationKeyKeepSingleRegistration`
- [`SandboxGatewayConcurrencyRaceTest`](../../../../core/src/test/java/com/openjiuwen/core/sysop/sandbox/gateway/SandboxGatewayConcurrencyRaceTest.java) · `concurrentProviderMissConvergesToSingleInstanceAndCoalescesSameKeyColdCreate`
