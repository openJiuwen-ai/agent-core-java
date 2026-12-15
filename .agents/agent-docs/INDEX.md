# Java design and behavior guide

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Use this guide to move from an observed result to the Java classes that own it. The [architecture map](architecture/INDEX.md) explains the three Maven artifacts. The [specifications](specs/INDEX.md) describe current execution paths and link regression methods. For runnable examples, start in [examples](../../examples).

## Find the right boundary

| What you observe | Where to investigate |
| --- | --- |
| Several requests use the same resource ID | [Agent identity and resource lookup](specs/core_runtime/S_01_runtime-data-compatibility.md) → [DeepAgent session admission and shutdown](specs/harness/S_02_deep-agent-architecture.md) |
| A stream ends while a tool is active | [ReAct iterations, termination and tool events](specs/core_runtime/S_04_react-loop.md) → [Tool visibility and terminal stream ordering](specs/harness/S_05_tools-contract.md) → [Cancellation during a streaming agent call](specs/core_runtime/S_05_stream-cancellation.md) |
| A model call lasts longer than expected | [Model timeout precedence and retry settings](specs/core_runtime/S_11_model-timeouts.md) → [Task completion and stop conditions](specs/harness/S_11_goal-and-evaluation.md) |
| A task remains paused after restart | [Step ownership, pause and recovery](specs/core_runtime/S_02_session-step-checkpoints.md) → [Task rounds, pause and checkpoint evidence](specs/harness/S_03_task-loop.md) |
| A named team rejects a second request | [Named team activation and round finalization](specs/agent_teams/S_06_runtime-pool-dispatch.md) → [Team identity, session rebinding and recovery](specs/agent_teams/S_04_session-and-recovery.md) |
| A tool or memory rail is missing | [Optional rail providers](specs/harness/S_19_harness-providers.md) → [Tool registration and MCP server teardown](specs/core_runtime/S_08_tool-registration.md) |
| A saved message produces no memory | [Message validation and memory output](specs/memory/S_02_add-messages.md) → [Memory scope configuration and store migration](specs/memory/S_01_scope-and-stores.md) |
| A retriever loses the source of a match | [Document indexing and multi-base retrieval](specs/retrieval/S_02_document-and-query-flow.md) |
| A proposed skill update is partly applied | [Experience approval and partial retry](specs/agent_evolving/S_01_experience-approval.md) → [Evolution log and projected skill content](specs/agent_evolving/S_02_evolution-store.md) |

## Choose what to write

- For a behavior that exists on the branch, update a [specification](specs/INDEX.md). Its implementation and test links are relative to the checkout. The source link identifies the revision originally inspected.
- For an option under discussion, use the [design register](designs/INDEX.md) and [design guide](designs/README.md). Empty lifecycle directories contain a Git placeholder only.
- For the reason behind a change, use [feature records](features/INDEX.md), [fix records](bugfix/INDEX.md) and the [history index](DOCUMENT_HISTORY_INDEX.md). These records cover selected commits with traceable evidence.
- For a public walkthrough, use the [user documentation](../../documents/zh/SUMMARY.md) and [contribution guide](../../CONTRIBUTING.md). The [workflow directory](../README.md) links the development and review skills.

## Scope

The directory names follow the agent-core convention. A Java topic can refer to different classes, packaging or lifecycle behavior. Only Java evidence establishes the contract described here. An empty directory makes no claim about support for a feature in any release.
