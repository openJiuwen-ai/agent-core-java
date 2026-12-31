# Writing a behavior contract

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Lead with one observable outcome and its scope. Name the entry method, object that owns the state and the next boundary where a caller can observe it. Put alternatives into a small table when changing one input produces different outcomes.

## Example of scope

“Two task loops using the same session ID on the same DeepAgent compete for one admission slot” is a testable statement. Link [DeepAgent session admission and shutdown](../../../agent-docs/specs/harness/S_02_deep-agent-architecture.md) and a fixture that holds one call open. A throughput observation alone cannot establish that rule.

Use present tense for current behavior. Label a proposed change and an untested inference explicitly. Include a repository link, author or contributors, year, source type and revision for material adapted from another project. Redact secrets and use synthetic identifiers in examples.
