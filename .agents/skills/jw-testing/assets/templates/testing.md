# Verification record outline

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Use a short record that another maintainer can reproduce.

| Item | Record |
| --- | --- |
| Revision and scope | Git revision, Maven module and contract link. |
| Inputs | JDK, relevant flags, service dependencies and synthetic data. |
| Command | Exact invocation with secrets removed. |
| Observation | Test class and method, expected result and observed output. |
| Totals | Passed, failed, errored and skipped. Record excluded groups separately. |
| Limits | Unrun checks, environmental assumptions, cleanup and a reproducible next step. |

For a failure, include the smallest relevant trace with its cause and omit private data. See [the test workflow](../../references/testing-lifecycle.md).
