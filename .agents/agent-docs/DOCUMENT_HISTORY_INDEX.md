# Selected Java changes

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

These retrospective notes point to specific changes in Java history. Dates refer to the commits. Each record separates the original change from the current implementation and its regression checks.

| Commit date | Topic | Record | Git evidence |
| --- | --- | --- | --- |
| 2026-12-08 | Core runtime | [Runner initialization and preset configuration](bugfix/core_runtime/B_20261208_runner-config.md) | [e4ec6c04e](https://gitcode.com/openJiuwen/agent-core-java/commit/e4ec6c04e021b905c930173d7ab7a9c6577f6541) |
| 2026-12-08 | Core runtime | [Guarded tool results in context](features/core_runtime/F_20261208_tool-result-guard.md) | [0bc0279b4](https://gitcode.com/openJiuwen/agent-core-java/commit/0bc0279b4ba457b5c2d07db00e6810283d70bac6) |
| 2026-11-30 | Harness | [Timeout layers in DeepAgent YAML](features/harness/F_20261130_model-timeouts.md) | [8bcec8c7a](https://gitcode.com/openJiuwen/agent-core-java/commit/8bcec8c7ad1e60bff842369acbc3354d80906b01) |
| 2026-11-26 | Core runtime | [Checkpoint recovery ownership](bugfix/core_runtime/B_20261126_checkpoint-ownership.md) | [389b70aa4](https://gitcode.com/openJiuwen/agent-core-java/commit/389b70aa4244a5796de6adb56757de4f332f421b) |
| 2026-11-19 | Harness | [Stopping an active DeepAgent model stream](bugfix/harness/B_20261119_stream-cancellation.md) | [376a84fb9](https://gitcode.com/openJiuwen/agent-core-java/commit/376a84fb98dce5224a634553708a3ac15d20618e) |
| 2026-11-10 | Agent teams | [Event worker shutdown and restart](bugfix/agent_teams/B_20261110_event-bus-stop.md) | [3cb4d9f6b](https://gitcode.com/openJiuwen/agent-core-java/commit/3cb4d9f6b54b67513053d7c0c1f1f968cc55c3a5) |
| 2026-09-19 | Agent teams | [Team member worktrees](features/agent_teams/F_20260919_member-worktrees.md) | [02130f214](https://gitcode.com/openJiuwen/agent-core-java/commit/02130f2141f964760bd8523f235d605bc76a1f2a) |

See [current contracts](specs/INDEX.md), [designs](designs/INDEX.md) or the [documentation guide](INDEX.md).
