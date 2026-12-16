# Architecture page outline

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

## Boundaries

Identify the Maven module, packages, public surfaces and adjacent SPIs. Give each dependency arrow a single meaning. State whether a relationship is a package inclusion, call, event or ownership transfer.

## Sequence and state

Trace one useful successful call and one interrupted call. Label the session key, thread or executor, saved state and point of cleanup. A table of transitions can replace a diagram where it expresses the behavior more precisely.

## Checks

Link the existing specifications and the fixtures for both paths. Name gaps such as a provider integration that was only exercised with a fake. The [task loop diagram](../../../agent-docs/architecture/harness/architecture.md) illustrates how to scope a sequence.
