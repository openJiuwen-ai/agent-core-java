---
title: "Optional rail providers"
author: antonjli
id: S_19_harness-providers
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigBuilder.java
  - core/src/test/java/com/openjiuwen/harness/harness_config/HarnessRailProviderSpiTest.java
---

# Optional rail providers

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigBuilder.java), GitCode, 2026 (code repository).

`HarnessConfigBuilder.HarnessRailProvider` connects a rail name to a factory. The builder accepts explicit registrations and can discover service providers. The caller determines how to handle a missing implementation.

## Resolution branches

| Request | Expected result |
| --- | --- |
| Probe an optional rail with no provider on the classpath | `createOptionalRail` can return an empty optional. |
| Register a provider for a distinct name | Both optional creation and configured rail resolution can reach that provider. |
| Resolve an unknown built-in with no provider | Configuration resolution reports the missing entry point. |

Keep a core-only fixture for the absence case. Adding a dependency that supplies memory rails can change discovery and hide that branch. Trace configuration input through [Load a Harness configuration](S_12_manifest-declarative-assembly.md).

## Implementation and regression checks

[`HarnessConfigBuilder`](../../../../core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigBuilder.java)

- [`HarnessRailProviderSpiTest`](../../../../core/src/test/java/com/openjiuwen/harness/harness_config/HarnessRailProviderSpiTest.java) · `createOptionalRailIsEmptyWhenProviderIsMissing`
- [`HarnessRailProviderSpiTest`](../../../../core/src/test/java/com/openjiuwen/harness/harness_config/HarnessRailProviderSpiTest.java) · `registeredProviderIsUsedByCreateOptionalRailAndResolveRails`
- [`HarnessRailProviderSpiTest`](../../../../core/src/test/java/com/openjiuwen/harness/harness_config/HarnessRailProviderSpiTest.java) · `unknownBuiltinRailWithoutProviderThrowsEntryPointError`
