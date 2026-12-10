# Contributing to openJiuwen Core Java

Thank you for your interest in contributing. This repository provides the Java SDK and runtime for agents, workflows, sessions, memory, retrieval, security, and system operations on **openJiuwen**. Contributions may target framework code, examples, or documentation.

## Before You Start

- **Agent Service** (HTTP ingress, A2A, middleware and external-service adapters) belongs in [agent-runtime-java](https://gitcode.com/openJiuwen/agent-runtime-java). This repo should stay focused on the agent SDK and its runtime.
- Read [README.md](README.md), [AGENTS.md](AGENTS.md), and the [development guide](documents/zh/2.开发指南/README.md) (Chinese) for the module layout and architecture rules.

## Development Setup

1. Install **Java 17+** and **Maven 3.9+**.
2. Clone and build this repository:

   ```bash
   git clone https://gitcode.com/openJiuwen/agent-core-java.git
   cd agent-core-java
   mvn clean install -DskipTests
   ```

## Running Tests

The root Maven reactor contains `core/`, `retrieval/`, and `memory/`. Run the default tests from the repository root:

```bash
mvn test
```

Run a targeted test in one module (`retrieval` and `memory` require their sibling modules to be installed first):

```bash
mvn -pl core test -Dtest=ClassName
```

Build and verify all modules:

```bash
mvn clean verify
```

Default test runs exclude `system-test` tagged tests (`perftest` as well in `core`). Check the module POM and test prerequisites before running tests that need external services.

## Code Guidelines

- Treat documented public APIs, examples, and README snippets as public API: keep them in sync when behavior changes.
- Preserve the Card/Config split: cards define identity and metadata (`AgentCard`, `ToolCard`, `WorkflowCard`, `SysOperationCard`); runtime behavior belongs in configs, agents, managers, or resource instances.
- `com.openjiuwen.core.singleagent` is the current single-agent API; `com.openjiuwen.core.singleagent.legacy` is kept for compatibility only.
- `Runner.resourceMgr` is shared process-global state: use stable IDs and keep tests isolated.
- Follow the coding standard in [.claude/rules/coding-standard.md](.claude/rules/coding-standard.md) (full rule set: [.claude/skills/coding-standard-full/SKILL.md](.claude/skills/coding-standard-full/SKILL.md)). New files use explicit code instead of new Lombok annotations; log through SLF4J with a `private static final` logger; do not use `Executors.newCachedThreadPool()` or `Executors.newFixedThreadPool()`.
- Prefer small, targeted diffs; do not refactor unrelated code.

## AI-Assisted Development

Use a coding assistant to trace unfamiliar code and its tests, suggest small
refactors, and investigate performance bottlenecks. Start at the repository root
and give the assistant the affected module, expected behavior, and relevant tests.
`AGENTS.md` contains the shared project guidance. Claude Code imports it through
`CLAUDE.md` and uses `.claude/settings.json` for project permissions and language.
If your assistant needs explicit context, point it to `AGENTS.md` and the
relevant `SKILL.md`.
[Shared instructions](AGENTS.md) · [Claude Code entry point](CLAUDE.md) ·
[Project settings](.claude/settings.json) · [Detailed rules](.claude/rules/)

- Improve readability by checking naming, control flow, and duplicated logic
  against the Java standards and nearby code. Use small refactors and run the
  relevant tests to check that existing behavior still holds.
  [Full Java standards](.claude/skills/coding-standard-full/SKILL.md) ·
  [Clean Code](.claude/skills/devflow-clean-code/SKILL.md) ·
  [Refactoring guide](.claude/skills/refactor-guide/SKILL.md)
- Measure performance before changing code. The tuning skill covers JMH
  benchmarks, JFR profiling, and hot paths such as LLM requests and JSON
  processing. The JVM troubleshooting skill helps diagnose high CPU usage,
  memory pressure, and thread contention. In a performance PR, report the
  before-and-after results using the same JDK, JVM settings, and workload.
  [Java performance tuning](.claude/skills/performance-tuning/SKILL.md) ·
  [JVM troubleshooting](.claude/skills/jvm-troubleshoot/SKILL.md)
- DevFlow supports requirements, design, test-driven development, bug fixes,
  review, and delivery. Code templates cover cards, services, tools, and tests.
  The test scenarios cover cases such as null input and concurrent access.
  [DevFlow](.claude/skills/using-devflow/SKILL.md) ·
  [Code templates](.claude/templates/README.md) ·
  [Test scenarios](.claude/test-scenarios/README.md)
- Refer to runnable examples when working on Agent Teams or workflows. The
  Team Skill Creator also provides templates for reusable roles and workflows.
  [Agent Team guide](.claude/skills/agent-team-guide/SKILL.md) ·
  [Workflow guide](.claude/skills/workflow-guide/SKILL.md) ·
  [Team Skill Creator](.claude/skills/team-skill-creator/SKILL.md)

The repository includes a setup guide for Caveman, an optional third-party
Claude Code plugin that shortens assistant replies to reduce output tokens.
The guide covers local installation, configuration, and verification.
[Caveman setup guide](.claude/skills/caveman-install/SKILL.md)

### Test Result Analysis

PR !602 proposes these skills and documents their input and report formats.
[Skill definitions in PR !602](https://gitcode.com/openJiuwen/agent-core-java/merge_requests/602)

- `perf-analysis` compares throughput, success rates, and latency percentiles
  across concurrency levels in `special-test-runtime` load tests. It identifies
  where throughput levels off and flags regressions against a comparable baseline.
- `soak-analysis` checks whether a long-running `special-test-runtime` test ran
  for its planned duration. It tracks success rates, heap use, thread counts,
  and garbage collection over time to surface potential stability issues.
- `shallow-failure-analysis` uses CI failure logs or Maven Surefire XML for
  initial triage. When many tests fail, it groups cases by reported cause and
  cites evidence for likely SDK regressions, test defects, or environment issues.

## Documentation

- User-facing guides live under `documents/zh/`. Update the relevant page and [documents/zh/SUMMARY.md](documents/zh/SUMMARY.md) when adding a new topic.
- Update [README.md](README.md) and [README.zh.md](README.zh.md) when changing scope, dependencies, or quick-start steps.
- Keep the examples under `examples/` runnable when the APIs they use change.

## Pull Requests

1. Fork the repository and create a feature branch from `develop`.
2. Make sure the build passes (`mvn clean install -DskipTests`) and the tests of the modules you change pass.
3. Start the commit subject with the change type, such as `feat:`, `fix:`, `docs:`, or `test:`; a scope is optional, for example `fix(harness): ...`.
4. Describe **what** changed and **why**; link related issues if any.
5. For behavior changes, note the impact on public APIs, configuration, and the documents that describe them.

## Issues

When reporting bugs, include:

- Java and Maven versions
- Steps to reproduce (commands, code snippets)
- Expected vs actual behavior
- Relevant logs (trimmed)

For feature requests, explain the use case and whether it fits this repo vs agent-runtime-java.

Do not report security vulnerabilities in a public issue; follow [SECURITY.md](SECURITY.md).

## License

By contributing, you agree that your contributions will be licensed under the [Apache License 2.0](LICENSE).
