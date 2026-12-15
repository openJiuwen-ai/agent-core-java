# Failure boundaries in the Java runtime

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

- **Construction.** If setup fails after acquiring a resource, release that attempt's claims. Exercise the [shared and sole owner cases](../../../agent-docs/specs/harness/S_01_public-api-and-construction.md).
- **Asynchronous work.** Retain ownership while a callback is still cleaning up. Test stop from the callback and from a separate thread. See [Coordination, polling and event worker shutdown](../../../agent-docs/specs/agent_teams/S_03_coordination-protocol.md).
- **Interrupted output.** Inspect whether a partial result has already escaped before replaying a request. See [Context identity and overflow recovery](../../../agent-docs/specs/core_runtime/S_06_context-recovery.md).
- **Persistence.** Test the failure between two writes and inspect what retry will replay. See [Experience approval and partial retry](../../../agent-docs/specs/agent_evolving/S_01_experience-approval.md).
- **Paths.** Check path containment under the configured root, including symbolic links. See [Builder registration and generated skill paths](../../../agent-docs/specs/dev_tools/S_01_builder-and-skill-output.md).

Review the existing [Java security rules](../../../../.claude/rules/java-security.md) and [logging rules](../../../../.claude/rules/logging.md) when handling credentials or external input.
