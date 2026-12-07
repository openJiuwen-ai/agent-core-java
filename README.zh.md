# openJiuwen Core Java

[中文版](README.zh.md) | [English Version](README.md)

## 简介

**openJiuwen Core Java** 是 openJiuwen 面向 Java 生态的独立框架实现，是一款面向大模型应用的 Java 软件开发工具包，为运行在 **openJiuwen** 框架上的智能体提供高性能运行时。这款开发工具包不仅封装了 Agent 创建、工作流编排、大模型与工具调用等多层次、易上手的对外接口；还内置了支持异步 IO、流式处理的高性能运行时，实现智能体的状态保存和中断接续；更配备了全链路观测等一系列智能体调试调优工具。**openJiuwen Core Java** 开发工具包兼顾灵活性与稳定性，助力开发者高效构建稳定的大模型应用。

## 为什么选择openJiuwen Core Java?

- **开箱即用的组件**：提供丰富的预置组件，包括意图识别、提问器、大模型调用、工具组件等，大幅降低开发门槛。

- **高效精准的任务执行**：内置高性能执行引擎，支持异步并行图执行、组件并发、流式处理等能力，确保Agent在执行任务时的高效性与精准性。

- **灵活可控的多工作流跳转能力**：支持Agent在同一会话中管理多个工作流，支持用户在不同工作流间自由切换，由框架保障被打断工作流的断点接续。解决了用户在同一对话中切换不同任务场景的需求，提供了灵活的多任务管理能力。

- **丰富的存储支持**：内置多种存储后端支持，包括向量数据库（Milvus、Chroma、PostgreSQL/pgvector）、键值存储、图数据库等，满足不同的数据持久化需求。

## 快速开始

![集群模式演示](documents/zh/images/cluster-mode.gif)

### 环境要求

- **操作系统**：兼容Windows、Linux、macOS。
- **Java 版本**：Java 17或更高版本。
- **构建工具**：Maven 3.9+。

### 安装



**从源码构建**

```bash
git clone <repository-url>
cd agent-core-java
mvn clean install -DskipTests
```

然后将agent-core-java加入你的maven项目依赖
```xml
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-java</artifactId>
    <version>0.1.18</version>
</dependency>
```

### 样例

可运行示例都在 `examples/` 目录下：[examples/agent_builder](examples/agent_builder/) 是最小的 Agent 示例，
[examples/agent_teams](examples/agent_teams/) 是团队协作示例，各目录自带编译与运行说明。

需要 `WorkflowAgent` 的完整讲解（工作流卡片、组件注册、`QuestionerComponent` 中断与
`InteractiveInput` 恢复）时，见
[执行器Runner.md](documents/zh/2.开发指南/高阶用法/执行器Runner.md)。

原先 `examples/workflow_agent/` 下的金融场景示例已不在当前代码树中，此处曾展示的示例代码一并移除。

## 架构设计

![openJiuwen 架构图](documents/zh/images/agent-core-java架构图.png)

**openJiuwen Core Java**作为openJiuwen架构的核心引擎，核心能力包括：

* **SDK接口层**：聚焦大模型应用的开发需求，为开发者提供Java SDK接口。接口能力覆盖Agent实例创建、工作流设计与编排、大模型调用及输出结果解析、提示词模板构建与动态填充，并支持本地工具调用外部服务。

* **Agent引擎**：针对ReAct智能交互与工作流自动跳转两大场景，通过构建Agent控制器，支撑复杂任务规划、工具选择与调用、工作流任务切换。内置开箱即用的标准化组件，降低Agent的开发门槛。提供Agent运行时环境，同时配套对话历史上下文管理、基础工具集等底层能力。

* **高性能图执行引擎**：基于Pregel模型的异步并行图执行器，支持组件并发执行、状态中断与恢复、流式数据传输。

## 功能特性

### **Agent编排**

**openJiuwen Core Java**内置了**ReActAgent**和**WorkflowAgent**两类预置智能体，功能丰富、开发灵活，可满足不同场景下的智能需求。

- **ReActAgent**：遵循ReAct（Reasoning + Action）规划范式，以**思考→行动→观察**的循环迭代完成任务。凭借强大的多轮推理与自我修正能力，具备动态决策和环境适应特性，适用于需复杂推理、策略调整的多样化场景。

- **WorkflowAgent**：专注多步骤任务导向的流程自动化，严格按照用户预定义流程高效执行复杂任务，也能够随着用户意图的变更灵活切换任务。其侧重于基于预设流程实现任务的规范化与高效化执行，适用于任务结构清晰、可拆解为多步骤的场景。

### **高性能执行引擎**

**openJiuwen Core Java**提供高性能执行引擎，支持分布式部署与低成本运行，可有效解决海量智能体执行效率低、运维成本高的痛点，为大规模智能体集群运转及行业级生产应用落地提供坚实支撑。

- **异步并行图执行器**：具备组件并发执行、异步IO处理、结构化上下文管理能力，支持多工作流任务高效并行处理，实现异构组件的灵活调用。

- **组件基础能力**：支持组件间流批一体传值、动态跳转、状态中断与恢复，同时提供组件动态配置与多实例管理功能。

- **数据存储与流式处理**：提供流式输出、组件间流式传输等数据管控能力，可对接外部存储系统实现智能体上下文数据外置，助力分布式场景下的弹性扩展。

### **存储支持**

支持多种存储后端，满足不同的数据持久化需求：

- **向量存储**：Milvus、Chroma、PostgreSQL/pgvector、内存向量存储
- **图存储**：基于内存的图数据存储
- **键值存储**：数据库-backed KV存储、内存KV存储
- **对象存储**：本地对象存储客户端

## 项目结构

```
agent-core-java/
├── src/main/java/com/openjiuwen/core/
│   ├── application/          # Agent应用层
│   │   ├── llm/             # LLM Agent
│   │   ├── workflow/        # Workflow Agent
│   │   └── schema/          # 配置Schema
│   ├── controller/           # Agent控制器
│   ├── foundation/           # 基础设施层
│   │   ├── llm/             # 大模型客户端
│   │   ├── tool/            # 工具系统
│   │   ├── store/           # 存储系统
│   │   └── prompt/          # 提示词模板
│   ├── graph/               # 图执行引擎
│   ├── memory/              # 记忆系统
│   ├── context/             # 上下文管理
│   ├── runner/              # 运行器
│   └── session/             # 会话管理
├── src/test/                # 测试代码
├── examples/                # 示例代码
└── documents/               # 文档
    └── zh/                  # 中文文档
        └── SUMMARY.md       # 开发指南与 API 文档导航
```

## 完整文档

完整文档索引请参考 [documents/zh/SUMMARY.md](documents/zh/SUMMARY.md)。

文档入口分为两层：

- [开发指南总入口](documents/zh/2.开发指南/README.md)：先按主题理解能力、阅读顺序和推荐接入路径。
- [API文档](documents/zh/2.开发指南/API文档/README.md)：再按 `com.openjiuwen.core` 包结构查看模块 README、子包和类型页。

建议先从开发指南进入，再按问题查看对应栏目：

- [基础功能](documents/zh/2.开发指南/基础功能/README.md)：模型接入、提示词模板和工具系统。
- [多智能体](documents/zh/2.开发指南/多智能体/README.md)：group 组织、协作模式与 agent 能力暴露。
- [工作流](documents/zh/2.开发指南/工作流/README.md)：工作流图、组件体系与执行路径。
- [高阶用法](documents/zh/2.开发指南/高阶用法/README.md)：检索、记忆、上下文、Session、Runner、Skills 等能力。
- [API文档](documents/zh/2.开发指南/API文档/README.md)：应用层、控制器、foundation、graph、memory、session、workflow 等包索引。

## 特性开发示例

以下为适合外部开发者参与的建议特性。每个特性配套一篇开发文档，说明基于 SDK 的构建过程，可作为特性开发的起点。

| 特性 | 说明 | 开发文档 |
|------|------|---------|
| ReActAgent | 创建提示词、使用插件，构建并执行 `ReActAgent` | [documents/zh/2.开发指南/智能体/构建ReActAgent.md](documents/zh/2.开发指南/智能体/构建ReActAgent.md) |
| DeepAgent | 在 `ReActAgent` 之上扩展工作区、Rails、Skill、Tool 和权限中断 | [documents/zh/2.开发指南/高阶用法/DeepAgent/DeepAgent使用指南.md](documents/zh/2.开发指南/高阶用法/DeepAgent/DeepAgent使用指南.md) |
| AgentTeams | 按 Leader-Teammate 模式构建多智能体协作团队 | [documents/zh/2.开发指南/智能体团队/AgentTeams.md](documents/zh/2.开发指南/智能体团队/AgentTeams.md) |
| 上下文引擎 | 创建 `ContextEngine` 和上下文、追加消息并构造窗口，通过 `ContextProcessor` 压缩或卸载消息 | [documents/zh/2.开发指南/高阶用法/上下文引擎.md](documents/zh/2.开发指南/高阶用法/上下文引擎.md) |
| 工作流 | 创建 `Workflow` 实例、注册组件、建立连接，通过 `invoke(...)` / `stream(...)` 执行 | [documents/zh/2.开发指南/工作流/构建工作流.md](documents/zh/2.开发指南/工作流/构建工作流.md) |
| WorkflowAgent | 用预置组件编排工作流，创建并执行 `WorkflowAgent` | [documents/zh/2.开发指南/智能体/构建WorkflowAgent.md](documents/zh/2.开发指南/智能体/构建WorkflowAgent.md) |

## 参与贡献

我们欢迎所有形式的贡献，包括但不限于:
- 提交问题和功能建议
- 改进文档
- 提交代码
- 分享使用经验

贡献流程见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## Community 联系人

- GitCode 账号：shenwei
- 邮箱：ultrarelax@163.com

## 开源许可证

本项目依据Apache-2.0许可证授权。

本产品仅作为流程编排工具，不包含 AI 模型能力；用户在连接 AI 模型用于特定业务场景时，需自行承担欧盟 AI 法案等相关合规义务。

