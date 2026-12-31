---
title: "Model timeout precedence and retry settings"
author: antonjli
id: S_11_model-timeouts
type: S
modules:
  - core-runtime
files:
  - core/src/main/java/com/openjiuwen/core/foundation/llm/modelclients/ModelTimeoutResolver.java
  - core/src/main/java/com/openjiuwen/core/foundation/llm/schema/ModelClientConfig.java
  - core/src/main/java/com/openjiuwen/core/foundation/llm/classification/ModelCallRetryPolicy.java
  - core/src/main/java/com/openjiuwen/harness/schema/config/ModelConfigMapper.java
  - core/src/main/java/com/openjiuwen/deepagents/DeepAgentsFactory.java
  - core/src/test/java/com/openjiuwen/core/foundation/llm/modelclients/ModelTimeoutConfigTest.java
  - core/src/test/java/com/openjiuwen/harness/schema/config/ModelConfigMapperTest.java
  - core/src/test/java/com/openjiuwen/core/foundation/llm/classification/ModelCallRetryPolicySystemPropertyTest.java
  - core/src/test/java/com/openjiuwen/deepagents/DeepAgentsFactoryCompatibilityTest.java
---

# Model timeout precedence and retry settings

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/core/foundation/llm/modelclients/ModelTimeoutResolver.java), GitCode, 2026 (code repository).

Resolve the timeout at the phase where it applies. The Harness YAML mapper supplies client fields, and the core resolver supplies values for omitted settings. The following values describe the resolver at this revision.

| Phase | Selection in order |
| --- | --- |
| Connect | Explicit `connect_timeout_seconds`, valid JVM connect property, then 10 seconds. |
| Stream idle | Per-call idle override when supplied, explicit `stream_idle_seconds`, valid JVM idle property, then 600 seconds. |
| Header wait | Explicit legacy `timeout`, valid legacy JVM timeout, then the configured or resolved stream idle value. |

## Diagnose a surprising deadline

The factory test sets connect to 12 seconds, idle to 300 and legacy timeout to 120. Inspect the mapped values and the legacy explicitness flag. Applying the legacy setting to every phase would erase the distinction. A per-call override must leave the shared config unchanged for the next invocation.

Retries are resolved separately. Capture the effective retry count and policy flags before comparing the wall time of a call with one transport deadline. The mapper and resolver tests cover configuration. They do not generate a real TCP timeout.

## Implementation and regression checks

[`ModelTimeoutResolver`](../../../../core/src/main/java/com/openjiuwen/core/foundation/llm/modelclients/ModelTimeoutResolver.java) · [`ModelClientConfig`](../../../../core/src/main/java/com/openjiuwen/core/foundation/llm/schema/ModelClientConfig.java) · [`ModelCallRetryPolicy`](../../../../core/src/main/java/com/openjiuwen/core/foundation/llm/classification/ModelCallRetryPolicy.java) · [`ModelConfigMapper`](../../../../core/src/main/java/com/openjiuwen/harness/schema/config/ModelConfigMapper.java) · [`DeepAgentsFactory`](../../../../core/src/main/java/com/openjiuwen/deepagents/DeepAgentsFactory.java)

- [`ModelTimeoutConfigTest`](../../../../core/src/test/java/com/openjiuwen/core/foundation/llm/modelclients/ModelTimeoutConfigTest.java) · `layersConfiguredIndependently`
- [`ModelTimeoutConfigTest`](../../../../core/src/test/java/com/openjiuwen/core/foundation/llm/modelclients/ModelTimeoutConfigTest.java) · `perCallOverrideDoesNotPolluteSharedConfig`
- [`ModelTimeoutConfigTest`](../../../../core/src/test/java/com/openjiuwen/core/foundation/llm/modelclients/ModelTimeoutConfigTest.java) · `legacySystemPropertyOnlyOverridesHeaderWait`
- [`ModelConfigMapperTest`](../../../../core/src/test/java/com/openjiuwen/harness/schema/config/ModelConfigMapperTest.java) · `toClientConfig_invalidLayerIsRejected`
- [`ModelCallRetryPolicySystemPropertyTest`](../../../../core/src/test/java/com/openjiuwen/core/foundation/llm/classification/ModelCallRetryPolicySystemPropertyTest.java) · `explicitConfigurationWinsOverSystemProperties`
- [`DeepAgentsFactoryCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/deepagents/DeepAgentsFactoryCompatibilityTest.java) · `factoryShouldReadModelTimeoutsFromYaml`
- [`DeepAgentsFactoryCompatibilityTest`](../../../../core/src/test/java/com/openjiuwen/deepagents/DeepAgentsFactoryCompatibilityTest.java) · `factoryShouldUseJvmDefaultsForOmittedYamlSettings`
