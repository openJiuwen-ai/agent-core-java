# Working on agent-core-java

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Use the [repository instructions](../AGENTS.md) for the build, style and review rules. The [documentation guide](agent-docs/INDEX.md) links runtime behavior to Java source and tests. The [specification index](agent-docs/specs/INDEX.md) is the fastest way to look up a method or subsystem.

## Start with a question

| Question | First stop |
| --- | --- |
| Which object owns a session, a tool or a worker? | [Module boundaries and execution diagrams](agent-docs/architecture/INDEX.md) |
| What happens on failure or cancellation? | [Current contracts](agent-docs/specs/INDEX.md) |
| Why was a path changed? | [Selected changes with Git evidence](agent-docs/DOCUMENT_HISTORY_INDEX.md) |
| Where can I outline a new solution? | [Design notes and lifecycle](agent-docs/designs/README.md) |

## Contributor workflows

| Skill | Use it for |
| --- | --- |
| [jw-coding-flow](skills/jw-coding-flow/SKILL.md) | Choose a route for an implementation, investigation or documentation task. |
| [jw-design](skills/jw-design/SKILL.md) | Separate current behavior from a proposal and maintain links to evidence. |
| [jw-dev](skills/jw-dev/SKILL.md) | Trace Java call sites, implement a change and record its effects. |
| [jw-testing](skills/jw-testing/SKILL.md) | Select the module and reproduce a boundary with JUnit. |
| [jw-review](skills/jw-review/SKILL.md) | Review an API, state transition or resource lifetime against its tests. |

These workflows link to the existing [architecture rules](../.claude/rules/architecture.md) and [development guides](../.claude/skills/using-devflow/SKILL.md). Pick the guidance relevant to the task. The [contribution guide](../CONTRIBUTING.md) covers the pull request process.
