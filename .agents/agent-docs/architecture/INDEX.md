# Java module boundaries

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

The root [POM](../../../pom.xml) names the reactor modules. A logical topic can involve more than one artifact. For example, the core artifact exposes a rail provider hook and memory tests exercise it with additional classes on the classpath.

```mermaid
flowchart TD
    M["memory"] --> R["retrieval"]
    M --> C["core"]
    R --> C
    C --> T["agentteams"]
    C --> H["harness and deepagents"]
    C --> S["core runtime and SPI"]
```

The upper arrows show Maven dependencies. The lower arrows show packages shipped inside `core`. Check the [core](../../../core/pom.xml), [retrieval](../../../retrieval/pom.xml) and [memory](../../../memory/pom.xml) POMs when following an optional dependency.

| Area | Production package | Read next |
| --- | --- | --- |
| Core runtime | [`core / com.openjiuwen.core`](../../../core/src/main/java/com/openjiuwen/core) | [Agent identity and resource lookup](../specs/core_runtime/S_01_runtime-data-compatibility.md) |
| Agent teams | [`core / com.openjiuwen.agentteams`](../../../core/src/main/java/com/openjiuwen/agentteams) | [Team declarations and lazy construction](../specs/agent_teams/S_01_public-api-and-spec-flow.md) |
| Harness | [`core / com.openjiuwen.harness`](../../../core/src/main/java/com/openjiuwen/harness) | [DeepAgent construction and resource ownership](../specs/harness/S_01_public-api-and-construction.md) |
| Agent evolution | [`core / com.openjiuwen.agentevolving`](../../../core/src/main/java/com/openjiuwen/agentevolving) | [Experience approval and partial retry](../specs/agent_evolving/S_01_experience-approval.md) |
| Retrieval | [`retrieval / com.openjiuwen.retrieval`](../../../retrieval/src/main/java/com/openjiuwen/retrieval) | [Knowledge base and index compatibility](../specs/retrieval/S_01_index-compatibility.md) |
| Memory | [`memory / com.openjiuwen.memory`](../../../memory/src/main/java/com/openjiuwen/memory) | [Memory scope configuration and store migration](../specs/memory/S_01_scope-and-stores.md) |
| Auto harness | [`core / com.openjiuwen.auto_harness`](../../../core/src/main/java/com/openjiuwen/auto_harness) | [Optimization pipeline selection](../specs/auto_harness/S_01_pipeline-selection.md) |
| Developer tools | [`core / com.openjiuwen.dev_tools`](../../../core/src/main/java/com/openjiuwen/dev_tools) | [Builder registration and generated skill paths](../specs/dev_tools/S_01_builder-and-skill-output.md) |
| Extensions | [`core / com.openjiuwen.extensions`](../../../core/src/main/java/com/openjiuwen/extensions) | [Redis checkpoint configuration and ownership](../specs/extensions/S_01_redis-checkpointer.md) |

## Follow an execution

- [Resource lookup, execution and checkpoint ownership](core-runtime/overview.md) traces a single request.
- [Teams](agent-teams/overview.md) separates declaration, activation and member state. The [round diagram](agent-teams/architecture.md) shows what happens on a session switch.
- [Harness](harness/overview.md) traces configuration through session admission and cleanup. The [task loop diagram](harness/architecture.md) distinguishes tool completion from phase persistence.
- The [deepagents package](../../../core/src/main/java/com/openjiuwen/deepagents) also exposes a factory. The [store SPI](../../../core/src/main/java/com/openjiuwen/spi/store) supplies factories to adapters. Check imports before selecting one of the similarly named entry points.

## Mapping conventions

[MODULES.yaml](MODULES.yaml) lists the logical topics. [DOCUMENT_MODULE_MAP.yaml](DOCUMENT_MODULE_MAP.yaml) maps repository documentation directories under `agent-docs` to their primary Java roots. These are starting points. A specification's `files` field records all of its concrete implementation and test paths, including cross-module references.

Browse [all specifications](../specs/INDEX.md) or the [documentation guide](../INDEX.md).
