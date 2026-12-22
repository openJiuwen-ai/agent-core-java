---
title: "Package discovery and disabled entries"
author: antonjli
id: S_13_resources-packages
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigRegistry.java
  - core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigInfo.java
  - core/src/test/java/com/openjiuwen/harness/harness_config/HarnessConfigRegistryTest.java
---

# Package discovery and disabled entries

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigRegistry.java), GitCode, 2026 (code repository).

The registry supports an application choosing an available configuration and an operator inspecting a package. Each needs a different view of the same entry.

## Query behavior

| Operation | Use |
| --- | --- |
| `discover` | Enumerate available entries. A disabled configuration drops out of the result. |
| `inspect(packageName)` | Inspect entries in that package, including a disabled configuration. |
| `load` with an unknown ID | Report a missing key. A similarly named package does not substitute for that ID. |

To reproduce a discrepancy, compare both queries against the same registered fixture before and after disabling it. Restore the registration state after the check. Treat lookup results as input to [Load a Harness configuration](S_12_manifest-declarative-assembly.md).

## Implementation and regression checks

[`HarnessConfigRegistry`](../../../../core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigRegistry.java) · [`HarnessConfigInfo`](../../../../core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigInfo.java)

- [`HarnessConfigRegistryTest`](../../../../core/src/test/java/com/openjiuwen/harness/harness_config/HarnessConfigRegistryTest.java) · `discoverFiltersDisabledConfigs`
- [`HarnessConfigRegistryTest`](../../../../core/src/test/java/com/openjiuwen/harness/harness_config/HarnessConfigRegistryTest.java) · `inspectReturnsPackageConfigsEvenWhenDisabled`
- [`HarnessConfigRegistryTest`](../../../../core/src/test/java/com/openjiuwen/harness/harness_config/HarnessConfigRegistryTest.java) · `loadMissingConfigRaisesKeyStyleError`
