---
title: "Load a Harness configuration"
author: antonjli
id: S_12_manifest-declarative-assembly
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigLoader.java
  - core/src/main/java/com/openjiuwen/harness/harness_config/ResolvedHarnessConfig.java
  - core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigBuilder.java
  - core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigRegistry.java
  - core/src/test/java/com/openjiuwen/harness/harness_config/HarnessConfigLoaderTest.java
  - core/src/test/java/com/openjiuwen/harness/harness_config/HarnessConfigRegistryTest.java
---

# Load a Harness configuration

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigLoader.java), GitCode, 2026 (code repository).

A config ID, the file on disk and the resulting agent are separate stages of a load. This distinction identifies where a caller can supply a model or a workspace and where validation fails.

## From an ID to an agent

1. `HarnessConfigRegistry.load` locates a configuration by ID. An unknown ID fails at lookup. A registered path can still point at a missing file.
2. `HarnessConfigLoader` reads the file with its parameters and workspace root. The resolved object retains a normalized source path, rendered identity prompt, inline sections with priorities and sections sourced from files.
3. A prompt section without a name fails validation. Check this before debugging the eventual section order in [Prompt section selection and reporting](S_06_prompts-and-l10n.md).
4. `HarnessConfigBuilder` consumes the resolved object with the model and workspace to build the agent configuration. Construction and rollback continue in [DeepAgent construction and resource ownership](S_01_public-api-and-construction.md).

## Implementation and regression checks

[`HarnessConfigLoader`](../../../../core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigLoader.java) · [`ResolvedHarnessConfig`](../../../../core/src/main/java/com/openjiuwen/harness/harness_config/ResolvedHarnessConfig.java) · [`HarnessConfigBuilder`](../../../../core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigBuilder.java) · [`HarnessConfigRegistry`](../../../../core/src/main/java/com/openjiuwen/harness/harness_config/HarnessConfigRegistry.java)

- [`HarnessConfigLoaderTest`](../../../../core/src/test/java/com/openjiuwen/harness/harness_config/HarnessConfigLoaderTest.java) · `loadResolvesIdentityInlineAndFileSections`
- [`HarnessConfigLoaderTest`](../../../../core/src/test/java/com/openjiuwen/harness/harness_config/HarnessConfigLoaderTest.java) · `loadRejectsPromptSectionsWithoutName`
- [`HarnessConfigLoaderTest`](../../../../core/src/test/java/com/openjiuwen/harness/harness_config/HarnessConfigLoaderTest.java) · `loadRejectsMissingConfigFile`
- [`HarnessConfigRegistryTest`](../../../../core/src/test/java/com/openjiuwen/harness/harness_config/HarnessConfigRegistryTest.java) · `loadMissingConfigRaisesKeyStyleError`
