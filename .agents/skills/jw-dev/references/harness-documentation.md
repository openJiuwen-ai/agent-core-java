# Documenting a Harness change

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Start in the [assembly map](../../../agent-docs/architecture/harness/overview.md). Check whether a caller uses `com.openjiuwen.deepagents.DeepAgentsFactory`, `com.openjiuwen.harness.factory.HarnessFactory` or an already constructed agent.

| Change | Follow it through |
| --- | --- |
| New backend field | YAML mapping, direct config, omitted values and [effective resolver values](../../../agent-docs/specs/core_runtime/S_11_model-timeouts.md). |
| Prompt or rail | [Section report](../../../agent-docs/specs/harness/S_06_prompts-and-l10n.md), hook adaptation and [write-back](../../../agent-docs/specs/harness/S_04_rails-contract.md). |
| New tool | Registration, session visibility, call/result identity and cleanup. See [Tool visibility and terminal stream ordering](../../../agent-docs/specs/harness/S_05_tools-contract.md). |
| Session handling | [Admission](../../../agent-docs/specs/harness/S_02_deep-agent-architecture.md), abort, saved phase and reuse. |
| Child creation | [Rail precedence](../../../agent-docs/specs/harness/S_10_subagent-runtime.md) and [cache scope](../../../agent-docs/specs/harness/S_16_kv-cache-subagent-lifecycle.md). |

When user-visible behavior changes, align the [examples](../../../../examples/harness/README.md) and relevant public guide with the tested overload.
