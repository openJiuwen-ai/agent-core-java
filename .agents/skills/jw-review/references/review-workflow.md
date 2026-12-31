# Reviewing a diff

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Read the change against the intended base. Identify public callers, behavior contracts and the smallest test that would expose a regression. Trace changed lines into resource cleanup, errors and follow-up calls. Select the relevant review material.

| Artifact | Existing rubric |
| --- | --- |
| Requirements and specifications | [Specification review](../../../../.claude/skills/devflow-review/references/spec-review-rubric.md) |
| Design choices | [Design review](../../../../.claude/skills/devflow-review/references/design-review-rubric.md) |
| Implementation | [Code review](../../../../.claude/skills/devflow-review/references/code-review-rubric.md) |
| Regression coverage | [Test review](../../../../.claude/skills/devflow-review/references/test-review-rubric.md) |

Lead with reproducible findings. Give the location, triggering state and caller-visible consequence. Explain how an assertion or a smaller experiment could confirm the issue. Report remaining test gaps separately from demonstrated defects.
