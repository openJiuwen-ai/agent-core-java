---
name: jw-testing
description: "Select and run Maven tests for a Java contract, including streaming, ownership, failure and cleanup behavior."
---

# Test a Java contract

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/blob/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69/AGENTS.md), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Choose the artifact that owns the test file. Some code in `core` has integration coverage in `memory` or `retrieval`. The [index](../../agent-docs/specs/INDEX.md) lists test modules. Inspect the POM and the method's tags first.

```sh
mvn clean install -DskipTests
mvn -pl core -Dtest=TeamRuntimeManagerTest test
mvn -pl retrieval -Dtest=KnowledgeBaseConfigurationValidationTest test
mvn -pl memory -Dtest=LongTermMemoryAddMessagesResultTest test
```

Run the install when local sibling artifacts need to be built. The three targeted commands are independent examples. A compile with tests skipped cannot verify a behavior. Default runs exclude `system-test`, and core also excludes `perftest`.

For concurrent work, hold a specific scheduling point open and assert release after success, error and cancellation. Check the Surefire report for the actual method, failures and skips. Use the [testing lifecycle](references/testing-lifecycle.md), [result outline](assets/templates/testing.md) and [repository test guide](../../../.claude/rules/test-flow.md) for details.
