# Implementation planning outline

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Use this outline when a change spans modules or needs a staged migration.

1. Give one Java caller example and the observable difference after the change.
2. List the public types, configuration defaults, saved fields and module dependencies touched. Check the [artifact map](../../../agent-docs/architecture/INDEX.md).
3. Sequence the smallest changes that can be exercised independently. For each, identify the responsible class and a regression method.
4. Describe how to read data written by the previous version and how to release new resources after a failed setup.
5. Name the commands and external services needed for verification. List the contracts, guides and examples that will need edits.

The existing [test-driven plan](../../../../.claude/skills/devflow-tdd/references/plan-template.md) is available for a more detailed task breakdown.
