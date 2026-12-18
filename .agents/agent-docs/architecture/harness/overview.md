# Harness assembly and execution

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Use the [Harness examples](../../../../examples/harness/README.md) for configuration and the [DeepAgent example](../../../../examples/deep_agent/README.md) for application wiring. When reading code, first identify the factory and package selected by the caller.

| Stage | Entry | State to inspect |
| --- | --- | --- |
| Resolve | [`HarnessConfigLoader`](../../../../core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigLoader.java) | Source path, parameters, workspace and prompt sections. |
| Construct | [`HarnessFactory`](../../../../core/src/main/java/com/openjiuwen/harness/factory/HarnessFactory.java) | Acquired tool registrations, effective operation scope and configured rails. |
| Run | [`DeepAgent`](../../../../core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java) | Active session IDs, per-round outcomes, queue and cancellation state. |
| Delegate | [`TaskTool`](../../../../core/src/main/java/com/openjiuwen/harness/tools/subagent/TaskTool.java) | Child identity, selected child type and parent cache scope. |
| Shut down | [`DeepAgent`](../../../../core/src/main/java/com/openjiuwen/harness/deep_agent/DeepAgent.java) | Release callbacks, tools and agent-owned execution resources. |

The [`DeepAgentsFactory`](../../../../core/src/main/java/com/openjiuwen/deepagents/DeepAgentsFactory.java) entry also accepts configuration and model inputs. Inspect the [mapped backend settings](../../specs/core_runtime/S_11_model-timeouts.md) when comparing a YAML path with direct configuration.

Follow a [task loop round](architecture.md) or check [rollback after a failed construction](../../specs/harness/S_01_public-api-and-construction.md).
