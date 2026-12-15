# Preserving a useful change record

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Use the [history index](../../../agent-docs/DOCUMENT_HISTORY_INDEX.md) when future maintainers will need to know why an observable behavior changed. Link a specific Git change or issue. Record what the previous behavior affected, which input distinguishes it from today's result and where the regression lives.

Keep current behavior in [the specification](../../../agent-docs/specs/INDEX.md) so later changes have one place to update. If an old commit renamed a package, preserve its link and show today's package separately. Avoid copying private discussion, machine paths, credentials, complete logs or unrelated work notes.

A useful example is the [Runner initialization record](../../../agent-docs/bugfix/core_runtime/B_20261208_runner-config.md). It explains why test order matters and points back to the current lifecycle contract.
