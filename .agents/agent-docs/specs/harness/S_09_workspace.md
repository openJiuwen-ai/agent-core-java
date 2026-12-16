---
title: "Workspace provisioning and path checks"
author: antonjli
id: S_09_workspace
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/workspace/Workspace.java
  - core/src/main/java/com/openjiuwen/harness/workspace/DirectoryBuilder.java
  - core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java
  - core/src/test/java/com/openjiuwen/harness/workspace/DirectoryBuilderTest.java
  - core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentWorkspaceInitTest.java
---

# Workspace provisioning and path checks

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/workspace/Workspace.java), GitCode, 2026 (code repository).

`Workspace` describes the root and directory schema. Bootstrap has two independent decisions. The agent decides whether to provision a workspace, and the directory builder validates the names it materializes within that root.

## Initialization

1. Check the configured workspace root and auto-create flag. The tested initialization skips provisioning for a relative root and respects a disabled flag.
2. Once an absolute root is selected, entries below it use relative names. The builder's safety check rejects absolute names and traversal attempts.
3. Build the markers and default files. A second build should retain the contents of an existing user file.

Use a temporary root containing a pre-edited default file and inspect its bytes after a second initialization. This catches destructive initialization even when the directory tree looks correct.

## Implementation and regression checks

[`Workspace`](../../../../core/src/main/java/com/openjiuwen/harness/workspace/Workspace.java) · [`DirectoryBuilder`](../../../../core/src/main/java/com/openjiuwen/harness/workspace/DirectoryBuilder.java) · [`DeepAgent`](../../../../core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java)

- [`DirectoryBuilderTest`](../../../../core/src/test/java/com/openjiuwen/harness/workspace/DirectoryBuilderTest.java) · `buildCreatesMarkersAndDefaultFilesWithoutOverwriting`
- [`DirectoryBuilderTest`](../../../../core/src/test/java/com/openjiuwen/harness/workspace/DirectoryBuilderTest.java) · `isSafePathRejectsAbsoluteAndTraversalPaths`
- [`DeepAgentWorkspaceInitTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentWorkspaceInitTest.java) · `ensureInitializedSkipsRelativeWorkspacePath`
- [`DeepAgentWorkspaceInitTest`](../../../../core/src/test/java/com/openjiuwen/harness/deep_agent/DeepAgentWorkspaceInitTest.java) · `ensureInitializedHonorsAutoCreateWorkspaceFalse`
