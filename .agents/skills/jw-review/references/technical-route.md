# Review by technical risk

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

| Risk | Follow the change |
| --- | --- |
| API or dependency | Compare callers and examples. Check artifact direction against the [dependency rules](../../../../.claude/rules/dependency-management.md). |
| Global state | Find the registration key, owner, duplicate behavior and release path. Inspect [Runner configuration and resource ownership](../../../agent-docs/specs/core_runtime/S_03_runner-lifecycle.md). |
| Concurrency | Identify a conflicting pair of operations and the synchronization between them. Check [executor and thread guidance](../../../../.claude/rules/concurrency.md). |
| Serialized data | Compare old and new readers, defaults and recovery after a partial write. See [serialization rules](../../../../.claude/rules/json-serialization.md). |
| Errors and diagnostics | Trace the cause through completion or stream termination. Review [error codes](../../../../.claude/rules/error-codes-standard.md) and [redaction and logging](../../../../.claude/rules/logging.md). |
| Throughput claims | Verify resource identity, session reuse, timeouts and model behavior. See [performance guidance](../../../../.claude/skills/performance-tuning/SKILL.md). |

For each suspected issue, name a feasible input that reaches the changed line before proposing a correction.
