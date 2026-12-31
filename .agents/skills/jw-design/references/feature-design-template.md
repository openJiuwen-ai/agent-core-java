# Feature design checklist

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

For a change to a public Java capability, include a before-and-after caller example and the expected result. Consider each of the following only where it applies.

- Compare the overloads and defaults. Cover omitted, explicit and invalid configuration.
- State how an older stored record or an in-flight invocation is handled.
- Trace synchronous, asynchronous and streaming outcomes, including errors and cancellation.
- Identify which sample and public user guide would change.
- Define the smallest regression test and the first integration check.

Use the [design outline](../assets/templates/design.md) to record the chosen solution and the [feature record](../../jw-dev/assets/templates/feature.md) to summarize it after implementation.
