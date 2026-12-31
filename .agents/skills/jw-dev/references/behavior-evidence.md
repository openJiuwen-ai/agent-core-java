# Behavior evidence

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

State a falsifiable claim, then name the input, operation and output that would contradict it. Keep the revision of the source and the test environment visible.

| Evidence | What it can establish |
| --- | --- |
| Production branch and caller | Which inputs reach the operation and which errors leave it. |
| JUnit assertion and Surefire result | That a specific path and expectation ran under a particular configuration. |
| Example program | How a supported caller assembles the API. |
| Runtime measurement | What happened under the recorded settings and load. |

For example, the [provider tests](../../../agent-docs/specs/core_runtime/S_01_runtime-data-compatibility.md) establish lazy resolution. To claim that every request receives a fresh object, inspect the actual supplier and observe identity across calls. Include negative evidence when the test is disabled, filtered or still missing.
