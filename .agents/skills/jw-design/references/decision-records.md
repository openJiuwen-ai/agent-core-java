# Recording a decision

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Capture the date, participants or documented decision source, affected interfaces, options considered and the reason the selected option fits the constraints. Mark unresolved items explicitly.

For a persistent team, a useful decision record would explain whether a new session can reuse the same entry, what permits rebuilding it and what happens if rebuilding fails. Cite the [activation contract](../../../agent-docs/specs/agent_teams/S_06_runtime-pool-dispatch.md) and the discussion that established the intended behavior separately. A test demonstrates what the code does. It cannot establish who approved the choice.

Retain the previous decision when a later change supersedes it. Link the new evidence from both records and update the [register](../../../agent-docs/designs/INDEX.md).
