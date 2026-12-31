---
title: "DeepAgent construction and resource ownership"
author: antonjli
id: S_01_public-api-and-construction
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/factory/HarnessFactory.java
  - core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java
  - core/src/main/java/com/openjiuwen/deepagents/DeepAgentsFactory.java
  - core/src/test/java/com/openjiuwen/harness/factory/HarnessFactoryTest.java
  - core/src/test/java/com/openjiuwen/deepagents/DeepAgentsFactoryCompatibilityTest.java
---

# DeepAgent construction and resource ownership

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/factory/HarnessFactory.java), GitCode, 2026 (code repository).

`HarnessFactory.createDeepAgent` binds the agent configuration to tools, rails and a system operation. For callers starting in `com.openjiuwen.deepagents`, follow `DeepAgentsFactory` from the chosen overload to its resolved configuration. The path overloads accept a YAML file. A `HarnessConfig` object can also carry the identity and prompt sections directly.

## Construction and rollback

1. Resolve the working directory and carry `restrictToWorkDir` through to the local operation's sandbox restriction. Inspect the effective operation when diagnosing file access.
2. Track dynamically registered tools by owner. A successful caller can use the agent in a try-with-resources block.
3. If construction fails, release the claims acquired during this attempt. A sole registration becomes available for a new tool with the same ID. A shared tool remains usable by the live owner.

A useful failure probe registers a tool, forces a later construction step to fail and immediately tries a replacement. Repeat with a second live owner and check object identity in the Runner. See [Tool registration and MCP server teardown](../core_runtime/S_08_tool-registration.md).

## Implementation and regression checks

[`HarnessFactory`](../../../../core/src/main/java/com/openjiuwen/harness/factory/HarnessFactory.java) · [`DeepAgent`](../../../../core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java) · [`DeepAgentsFactory`](../../../../core/src/main/java/com/openjiuwen/deepagents/DeepAgentsFactory.java)

- [`HarnessFactoryTest`](../../../../core/src/test/java/com/openjiuwen/harness/factory/HarnessFactoryTest.java) · `createDeepAgentPassesRestrictToWorkDirIntoLocalSysOperation`
- [`HarnessFactoryTest`](../../../../core/src/test/java/com/openjiuwen/harness/factory/HarnessFactoryTest.java) · `createDeepAgentCanDisableSandboxRestrict`
- [`HarnessFactoryTest`](../../../../core/src/test/java/com/openjiuwen/harness/factory/HarnessFactoryTest.java) · `failedCreationReleasesDynamicallyRegisteredTool`
- [`HarnessFactoryTest`](../../../../core/src/test/java/com/openjiuwen/harness/factory/HarnessFactoryTest.java) · `failedCreationKeepsOtherOwnersTool`
- [`DeepAgentsFactoryCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/deepagents/DeepAgentsFactoryCompatibilityTest.java) · `factoryShouldAcceptHarnessConfigPathAndModel`
