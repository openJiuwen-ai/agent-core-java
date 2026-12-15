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
