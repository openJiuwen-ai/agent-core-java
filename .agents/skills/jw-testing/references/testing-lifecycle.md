# From a contract to a JUnit result

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

1. **Choose the fixture.** Follow the test link in the specification. Read its annotations, setup and teardown. Select the Maven module from the test path. A package name alone cannot tell you the artifact.
2. **Prepare dependencies.** Use the [root build instructions](../../../../AGENTS.md) to install sibling modules if needed. A test that depends on external credentials or services needs its own documented environment.
3. **Run the boundary.** For example, from the root run `mvn -pl core '-Dtest=TeamRuntimeManagerTest#temporaryTeamShouldBeRemovedAfterRound' test`. Inspect the assertion that observes removal.
4. **Check isolation.** For a static Runner setting or global provider, run a fresh JVM when initial state matters. For concurrency, synchronize the point of cancellation and assert that the next call can make progress.
5. **Read the report.** Inspect `<module>/target/surefire-reports/`. Record actual counts, tags, skipped methods and prerequisites separately. A selected method can be filtered out before test execution.

See the [test quality guide](../../../../.claude/skills/devflow-tdd/references/test-quality.md) for further review.
