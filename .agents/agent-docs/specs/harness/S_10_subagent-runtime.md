---
title: "Subagent configuration and rail precedence"
author: antonjli
id: S_10_subagent-runtime
type: S
modules:
  - harness
files:
  - core/src/main/java/com/openjiuwen/harness/subagents/SubAgentRailMergeSupport.java
  - core/src/main/java/com/openjiuwen/harness/subagents/CodeAgentFactory.java
  - memory/src/test/java/com/openjiuwen/harness/subagents/SubagentsCompatibilityTest.java
---

# Subagent configuration and rail precedence

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/core/src/main/java/com/openjiuwen/harness/subagents/SubAgentRailMergeSupport.java), GitCode, 2026 (code repository).

The code-agent factory combines its required rails with caller-provided rails. The order matters when both sides supply instances of the same class.

## Merge rules

| Custom input and mode | Result |
| --- | --- |
| No custom rails | Return the required list, including when the mode says replace. |
| Default, required or prepend | Custom entries come first. Deduplication by class keeps the first occurrence. |
| Append | Required entries come first before deduplication. |
| Replace with a non-empty list | Use the supplied custom list alone. |

The table follows `SubAgentRailMergeSupport` directly. The dedicated append/replace fixture is disabled at this revision. The active tests exercise the default merge and factory overrides.

Verify the surviving instance, especially when a custom rail carries a distinct configuration. A count of one cannot establish which object survived. Check parent runtime fallbacks again when the configured child is constructed. See [Subagent identity and cache scope](S_16_kv-cache-subagent-lifecycle.md) for the separate choice of child session ID.

## Implementation and regression checks

[`SubAgentRailMergeSupport`](../../../../core/src/main/java/com/openjiuwen/harness/subagents/SubAgentRailMergeSupport.java) · [`CodeAgentFactory`](../../../../core/src/main/java/com/openjiuwen/harness/subagents/CodeAgentFactory.java)

- [`SubagentsCompatibilityTest`](../../../../memory/src/test/java/com/openjiuwen/harness/subagents/SubagentsCompatibilityTest.java) · `buildCodeAgentConfigShouldMergeCustomRailsWithRequiredRailsByDefault`
- [`SubagentsCompatibilityTest`](../../../../memory/src/test/java/com/openjiuwen/harness/subagents/SubagentsCompatibilityTest.java) · `builtInSubagentFactoriesShouldSupportCustomRailMergeKwargs`
- [`SubagentsCompatibilityTest`](../../../../memory/src/test/java/com/openjiuwen/harness/subagents/SubagentsCompatibilityTest.java) · `createConfiguredSubagentShouldInheritParentRuntimeFallbacks`
