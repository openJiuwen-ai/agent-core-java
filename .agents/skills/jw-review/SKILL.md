---
name: jw-review
description: "Review agent-core-java diffs for caller-visible regressions, persistence compatibility, concurrency and test coverage."
---

# Review Java changes

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/AGENTS.md), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Read the requested diff with its surrounding declarations. Trace the highest-risk path using the [Java review map](references/technical-route.md). Check the closest [current contract](../../agent-docs/specs/INDEX.md) against production code and the actual assertions.

For a documentation change, follow links from the index, check that examples use the named package and compare stated failure behavior to the tests. Identify disabled or unexecuted cases. For a behavior change, review ownership, compatibility and error propagation before presentation details.

Use the [review workflow](references/review-workflow.md) to report reproducible findings with location, preconditions, effect and supporting evidence. Distinguish a verified defect from a gap in coverage. The [extended review guide](../../../.claude/skills/devflow-review/SKILL.md) provides additional rubrics.
