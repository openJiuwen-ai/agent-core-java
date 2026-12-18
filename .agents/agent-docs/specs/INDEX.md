# Java behavior specifications

> Source · openJiuwen contributors, [agent-core-java @ ae528ab3](https://gitcode.com/openJiuwen/agent-core-java/tree/ae528ab3a2e3eba3c9ad422a334bea7ee7025b69), GitCode, 2026 (code repository). Layout adapted from [agent-core @ 68ffe581](https://gitcode.com/openJiuwen/agent-core/tree/68ffe58161ad0d38fdf4c3a1bcfda21d22ea551c/.agents) by the same contributors, GitCode, 2026 (code repository).

Start from the behavior a caller can observe. Each entry links to its Java implementation and names regression methods in the owning Maven module. IDs are local to a topic directory. Some topics keep their agent-core numbers. Use the directory and the full filename when comparing repositories. The contracts here apply only to Java.

| Topic | Primary Java package | Example |
| --- | --- | --- |
| [Core runtime](core_runtime/S_01_runtime-data-compatibility.md) | [`com.openjiuwen.core`](../../../core/src/main/java/com/openjiuwen/core) | [react_agent](../../../examples/react_agent/README.md) |
| [Agent teams](agent_teams/S_01_public-api-and-spec-flow.md) | [`com.openjiuwen.agentteams`](../../../core/src/main/java/com/openjiuwen/agentteams) | [agent_teams](../../../examples/agent_teams/README.md) |
| [Harness](harness/S_01_public-api-and-construction.md) | [`com.openjiuwen.harness`](../../../core/src/main/java/com/openjiuwen/harness) | [harness](../../../examples/harness/README.md) |
| [Agent evolution](agent_evolving/S_01_experience-approval.md) | [`com.openjiuwen.agentevolving`](../../../core/src/main/java/com/openjiuwen/agentevolving) | [agent_evolving](../../../examples/agent_evolving/README.md) |
| [Retrieval](retrieval/S_01_index-compatibility.md) | [`com.openjiuwen.retrieval`](../../../retrieval/src/main/java/com/openjiuwen/retrieval) | [retrieval](../../../examples/retrieval/README.md) |
| [Memory](memory/S_01_scope-and-stores.md) | [`com.openjiuwen.memory`](../../../memory/src/main/java/com/openjiuwen/memory) | [graph_memory](../../../examples/graph_memory/README.md) |
| [Auto harness](auto_harness/S_01_pipeline-selection.md) | [`com.openjiuwen.auto_harness`](../../../core/src/main/java/com/openjiuwen/auto_harness) | [auto_harness](../../../examples/auto_harness/README.md) |
| [Developer tools](dev_tools/S_01_builder-and-skill-output.md) | [`com.openjiuwen.dev_tools`](../../../core/src/main/java/com/openjiuwen/dev_tools) | [skill_create](../../../examples/skill_create/README.md) |
| [Extensions](extensions/S_01_redis-checkpointer.md) | [`com.openjiuwen.extensions`](../../../core/src/main/java/com/openjiuwen/extensions) | [store](../../../examples/store/README.md) |

## Core runtime

Runner, agent calls, session recovery, workflows, tools and model clients.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Agent identity and resource lookup](core_runtime/S_01_runtime-data-compatibility.md) | `Runner` | `core` |
| 02 | [Step ownership, pause and recovery](core_runtime/S_02_session-step-checkpoints.md) | `StepCursor` | `core` |
| 03 | [Runner configuration and resource ownership](core_runtime/S_03_runner-lifecycle.md) | `Runner` | `core` |
| 04 | [ReAct iterations, termination and tool events](core_runtime/S_04_react-loop.md) | `ReActAgent` | `core` |
| 05 | [Cancellation during a streaming agent call](core_runtime/S_05_stream-cancellation.md) | `ReActAgent` | `core` |
| 06 | [Context identity and overflow recovery](core_runtime/S_06_context-recovery.md) | `ContextEngine` | `core` |
| 07 | [Workflow cancellation and checkpoint rollback](core_runtime/S_07_workflow-cancellation.md) | `Workflow` | `core` |
| 08 | [Tool registration and MCP server teardown](core_runtime/S_08_tool-registration.md) | `ToolManager` | `core` |
| 09 | [MCP stdio session and response reader lifetime](core_runtime/S_09_stdio-session.md) | `StdioClient` | `core` |
| 10 | [System operation cards and execution modes](core_runtime/S_10_system-operations.md) | `SysOperation` | `core` |
| 11 | [Model timeout precedence and retry settings](core_runtime/S_11_model-timeouts.md) | `ModelTimeoutResolver` | `core` |
| 12 | [Tool results entering model context](core_runtime/S_12_tool-result-guard.md) | `ToolResultGuardProcessor` | `core` |

## Agent teams

Team declarations, member runtimes, coordination and recovery.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Team declarations and lazy construction](agent_teams/S_01_public-api-and-spec-flow.md) | `LeaderTeammateAgentTeam` | `core` |
| 02 | [Role selection and backend ownership](agent_teams/S_02_team-agent-architecture.md) | `TeamAgent` | `core` |
| 03 | [Coordination, polling and event worker shutdown](agent_teams/S_03_coordination-protocol.md) | `CoordinationManager` | `core` |
| 04 | [Team identity, session rebinding and recovery](agent_teams/S_04_session-and-recovery.md) | `TeamAgent` | `core` |
| 05 | [Member submission, failure and streaming rounds](agent_teams/S_05_member-spawn-and-stream.md) | `InProcessSpawn` | `core` |
| 06 | [Named team activation and round finalization](agent_teams/S_06_runtime-pool-dispatch.md) | `TeamRuntimeManager` | `core` |
| 07 | [User routing, human participants and interrupts](agent_teams/S_07_interaction-views-and-hitt.md) | `Router` | `core` |
| 08 | [Task dependencies, claims and persistence failures](agent_teams/S_08_team-tools-contract.md) | `TeamBackend` | `core` |
| 09 | [Role-aware team prompts](agent_teams/S_09_prompts-and-rails.md) | `TeamRail` | `core` |
| 10 | [Transport readiness and endpoint ownership](agent_teams/S_10_messager-transport.md) | `TeamTransportRuntime` | `core` |
| 11 | [Model selection and allocator snapshots](agent_teams/S_11_models-pool-and-allocation.md) | `ModelAllocators` | `core` |
| 12 | [Member and execution state machines](agent_teams/S_12_schema-data-models.md) | `ExecutionStatus` | `core` |
| 13 | [Workspace locks and history queries](agent_teams/S_13_team-workspace.md) | `TeamWorkspaceManager` | `core` |
| 14 | [Team queries, events and trace lifetime](agent_teams/S_14_monitor-and-observability.md) | `TeamMonitor` | `core` |
| 16 | [Team display time and worktree names](agent_teams/S_16_top-level-utilities.md) | `TimeFormat` | `core` |
| 17 | [Plan submission and the approval handoff](agent_teams/S_17_team-plan.md) | `TeamTaskManager` | `core` |
| 18 | [Member worktree recovery and cleanup](agent_teams/S_18_member-worktrees.md) | `WorktreeManager` | `core` |

## Harness

DeepAgent assembly, task loops, rails, workspaces and child sessions.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [DeepAgent construction and resource ownership](harness/S_01_public-api-and-construction.md) | `HarnessFactory` | `core` |
| 02 | [DeepAgent session admission and shutdown](harness/S_02_deep-agent-architecture.md) | `DeepAgent` | `core` |
| 03 | [Task rounds, pause and checkpoint evidence](harness/S_03_task-loop.md) | `DeepAgent` | `core` |
| 04 | [Callback adaptation and tool decisions](harness/S_04_rails-contract.md) | `DeepAgentRail` | `core` |
| 05 | [Tool visibility and terminal stream ordering](harness/S_05_tools-contract.md) | `ProgressiveToolRail` | `core` |
| 06 | [Prompt section selection and reporting](harness/S_06_prompts-and-l10n.md) | `SystemPromptBuilder` | `core` |
| 07 | [Skill discovery and refresh](harness/S_07_skill-library-state.md) | `SkillUseRail` | `core` |
| 08 | [Permission checks and effective rules](harness/S_08_security-engine.md) | `PermissionEngine` | `core` |
| 09 | [Workspace provisioning and path checks](harness/S_09_workspace.md) | `Workspace` | `core` |
| 10 | [Subagent configuration and rail precedence](harness/S_10_subagent-runtime.md) | `SubAgentRailMergeSupport` | `memory` |
| 11 | [Task completion and stop conditions](harness/S_11_goal-and-evaluation.md) | `TaskCompletionRail` | `core` |
| 12 | [Load a Harness configuration](harness/S_12_manifest-declarative-assembly.md) | `HarnessConfigLoader` | `core` |
| 13 | [Package discovery and disabled entries](harness/S_13_resources-packages.md) | `HarnessConfigRegistry` | `core` |
| 14 | [Language server identity and document state](harness/S_14_lsp-integration.md) | `LSPServerManager` | `core` |
| 15 | [CLI session persistence](harness/S_15_cli-and-config.md) | `CliSessionStore` | `core` |
| 16 | [Subagent identity and cache scope](harness/S_16_kv-cache-subagent-lifecycle.md) | `TaskTool` | `core` |
| 18 | [SuperAgent lifecycle and delivery](harness/S_18_subagents-and-lifecycle.md) | `SuperAgentRuntime` | `core` |
| 19 | [Optional rail providers](harness/S_19_harness-providers.md) | `HarnessConfigBuilder` | `core` |

## Agent evolution

Approval, skill projections, trajectories and evaluation.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Experience approval and partial retry](agent_evolving/S_01_experience-approval.md) | `ExperienceManager` | `core` |
| 02 | [Evolution log and projected skill content](agent_evolving/S_02_evolution-store.md) | `EvolutionStore` | `core` |
| 03 | [Trajectory windows and snapshot order](agent_evolving/S_03_trajectory-registry.md) | `TrajectoryBuilder` | `core` |
| 04 | [Case ordering and model evaluation failures](agent_evolving/S_04_evaluation.md) | `BaseEvaluator` | `core` |

## Retrieval

Index compatibility, document ingestion and query merging.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Knowledge base and index compatibility](retrieval/S_01_index-compatibility.md) | `KnowledgeBase` | `retrieval` |
| 02 | [Document indexing and multi-base retrieval](retrieval/S_02_document-and-query-flow.md) | `SimpleKnowledgeBase` | `retrieval` |

## Memory

Scope configuration, migrations, message ingestion and graph episodes.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Memory scope configuration and store migration](memory/S_01_scope-and-stores.md) | `LongTermMemory` | `memory` |
| 02 | [Message validation and memory output](memory/S_02_add-messages.md) | `LongTermMemory` | `memory` |
| 03 | [Graph memory input and episode lookup](memory/S_03_graph-episodes.md) | `GraphMemory` | `memory` |

## Auto harness

Optimization workspace setup and pipeline selection.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Optimization pipeline selection](auto_harness/S_01_pipeline-selection.md) | `AutoHarnessOrchestrator` | `core` |

## Developer tools

Agent builders and generated skill output.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Builder registration and generated skill paths](dev_tools/S_01_builder-and-skill-output.md) | `AgentBuilderFactory` | `core` |

## Extensions

Checkpoint adapters and store provider discovery.

| ID | Contract | Start in | Test modules |
| --- | --- | --- | --- |
| 01 | [Redis checkpoint configuration and ownership](extensions/S_01_redis-checkpointer.md) | `RedisCheckpointer` | `core` |
| 02 | [Store provider discovery and registration](extensions/S_02_store-providers.md) | `KVStoreFactory` | `core`, `retrieval` |

See [architecture and module boundaries](../architecture/INDEX.md) or return to the [documentation guide](../INDEX.md).
