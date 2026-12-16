---
name: jw-dev
description: "Implement or investigate a scoped agent-core-java change from its public entry point through runtime state and tests."
---

# Implement a Java change

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/AGENTS.md), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

1. Follow the [caller and state flow](references/context-and-flows.md). Establish the selected class by its import. Distinguish a card's identity from configuration and runtime resources. For a Harness change see [Harness entry points](references/harness-documentation.md).
2. Describe the smallest observable delta with [behavior evidence](references/behavior-evidence.md). For multi-module work, use the [planning outline](references/feature-development-plan-template.md). For a regression, consult the [fix workflow](../../../.claude/skills/devflow-fix/SKILL.md).
3. Keep the diff local to the owning module. Apply the relevant [coding standard](../../../.claude/rules/coding-standard.md), [concurrency guidance](../../../.claude/rules/concurrency.md) and [failure checks](references/defensive-patterns.md). Use [focused tests](../jw-testing/SKILL.md) to close the loop.
4. Refresh affected user examples and current [specifications](references/spec-template.md). For a [feature record](assets/templates/feature.md), follow the [history guidance](references/development-memory.md). For a fix, use the [fix outline](assets/templates/bugfix.md) in the related issue or pull request.
