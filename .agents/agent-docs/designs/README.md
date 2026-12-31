# Writing a Java design note

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

First locate the affected [current contract](../specs/INDEX.md). For a documentation correction, update that contract directly. A separate design note helps when several choices remain plausible or a change crosses module boundaries.

## Example of a design question

If an API offers a second execution while an earlier stream is active, which Java object owns cancellation? A useful note distinguishes a Runner provider, an agent instance, a session and a handle to one call. Compare current [stream cancellation](../specs/core_runtime/S_05_stream-cancellation.md), [session admission](../specs/harness/S_02_deep-agent-architecture.md) and [team activation](../specs/agent_teams/S_06_runtime-pool-dispatch.md) before proposing a common behavior.

## File and lifecycle

1. Copy the [design outline](../../skills/jw-design/assets/templates/design.md) under `proposals/`. Choose a distinct, descriptive name. For a note with diagrams or fixtures use a directory with one entry page.
2. Link it from the [register](INDEX.md). Record unresolved alternatives, the proposed public behavior, compatibility costs and a test that could falsify each assumption.
3. When the team records a decision, link its evidence and reflect its actual status. On completion update the implementation and test links in the affected specifications. Preserve a route to the archived decision.

For a detailed component or architecture review, the repository already has a [component template](../../../.claude/skills/devflow-design/references/devflow-component-design-template.md) and an [architecture template](../../../.claude/skills/devflow-design/references/devflow-ar-design-template.md). Use the depth appropriate to the change.
