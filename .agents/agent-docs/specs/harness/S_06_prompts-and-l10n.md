---
title: "Prompt section selection and reporting"
author: antonjli
id: S_06_prompts-and-l10n
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/prompts/SystemPromptBuilder.java
  - core/src/main/java/com/openjiuwen/harness/prompts/PromptReport.java
  - core/src/test/java/com/openjiuwen/harness/prompts/SystemPromptBuilderTest.java
---

# Prompt section selection and reporting

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/prompts/SystemPromptBuilder.java), GitCode, 2026 (code repository).

The Harness builder extends the core prompt builder and selects sections according to its mode. Section identity is significant even when the displayed text is supplied by the application.

## Inspect a minimal prompt

| Input | Observable result |
| --- | --- |
| Identity and optional sections in `none` mode | Identity survives. An empty prompt would lose the agent's identity. |
| Identity, tools and an excluded section in the minimal-mode fixture | The allowed sections appear in order with a blank line between them. |
| A minimal report containing identity alone | The report records `minimal`, one section and the identity section name. |

When changing section providers, inspect both the built text and the report. A string match alone cannot distinguish the intended section from text repeated by another provider. For section sources see [Load a Harness configuration](S_12_manifest-declarative-assembly.md).

## Implementation and regression checks

[`SystemPromptBuilder`](../../../../core/src/main/java/com/openjiuwen/harness/prompts/SystemPromptBuilder.java) · [`PromptReport`](../../../../core/src/main/java/com/openjiuwen/harness/prompts/PromptReport.java)

- [`SystemPromptBuilderTest`](../../../../core/src/test/java/com/openjiuwen/harness/prompts/SystemPromptBuilderTest.java) · `noneModeBuildsOnlyIdentitySection`
- [`SystemPromptBuilderTest`](../../../../core/src/test/java/com/openjiuwen/harness/prompts/SystemPromptBuilderTest.java) · `minimalModeFiltersToWhitelistedSections`
- [`SystemPromptBuilderTest`](../../../../core/src/test/java/com/openjiuwen/harness/prompts/SystemPromptBuilderTest.java) · `buildReportCarriesHarnessModeIntoPromptReport`
