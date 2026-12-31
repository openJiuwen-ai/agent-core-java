---
name: jw-coding-flow
description: "Choose the agent-core-java workflow for an investigation, feature, fix, documentation update or review."
---

# Choose a Java work path

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/AGENTS.md), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Read [AGENTS.md](../../../AGENTS.md) and inspect the working tree. Identify the entry point and affected Maven module from the [architecture map](../../agent-docs/architecture/INDEX.md). Respect existing changes and select only the steps the task calls for.

| Request | Route |
| --- | --- |
| Explain a behavior | Start in [current contracts](../../agent-docs/specs/INDEX.md), read the linked Java method and tests, and report the scope of the evidence. |
| Compare implementation options | Use [jw-design](../jw-design/SKILL.md) and the relevant [design guidance](../../../.claude/skills/devflow-design/SKILL.md). |
| Add a capability or fix a regression | Trace the caller with [jw-dev](../jw-dev/SKILL.md). Capture a useful boundary in [jw-testing](../jw-testing/SKILL.md). |
| Change a document | Check paths, examples and claims against the branch. Keep proposals separate from current contracts. |
| Review work | Use [jw-review](../jw-review/SKILL.md) and the [contribution guide](../../../CONTRIBUTING.md). |

Close with the observed result, affected files, checks actually performed and any remaining uncertainty. For the extended workflow see [using-devflow](../../../.claude/skills/using-devflow/SKILL.md).
