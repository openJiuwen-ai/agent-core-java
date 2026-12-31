# Specification outline

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Copy the [metadata](../../jw-design/references/document-metadata.md) of a neighboring page and choose the next free ID in the same topic. Use the same title in the header and the first heading. Put the new link in [the index](../../../agent-docs/specs/INDEX.md).

## Scope and entry point

State the observable outcome in a sentence. Name the package, overload, object lifetime and configuration that select this path. Link the revision inspected and list the boundaries covered elsewhere.

## Success, failure and recovery

| Precondition | Operation | Observable outcome | State after return |
| --- | --- | --- | --- |
| Valid input | Main entry | Value or stream | Resources still owned |
| Controlled failure | Failing step | Exception or event | Rollback and retry state |

## Implementation and regression checks

Link the implementation file and the test file relative to this page. Include the precise method name with each test link. Explain what a fake, skipped test or partial assertion leaves unverified. See [Workflow cancellation and checkpoint rollback](../../../agent-docs/specs/core_runtime/S_07_workflow-cancellation.md) for an example.
