# sandbox

`com.openjiuwen.core.sysop.sandbox` 提供沙箱模式下的文件、命令、代码执行操作实现、沙箱网关与生命周期管理，以及后端（AIO、JiuwenBox）适配和模型类型。

## 类型

| 类型 | 说明 |
| --- | --- |
| [`Container`](sandbox/Container.md) | Java fallback 沙箱实例的可持久化描述符。 |
| [`ContainerManager`](sandbox/ContainerManager.md) | 已弃用的按隔离键缓存沙箱客户端的兼容管理器，新代码使用 `SandboxGateway`。 |
| [`SandboxClient`](sandbox/SandboxClient.md) | 已弃用的旧版沙箱客户端门面，封装 `fs`/`shell`/`code` 操作。 |
| [`SandboxCodeOperation`](sandbox/SandboxCodeOperation.md) | 沙箱代码执行操作，支持 `executeCode` / `executeCodeStream`。 |
| [`SandboxFsOperation`](sandbox/SandboxFsOperation.md) | 沙箱文件系统操作，支持读写、流式传输、目录列举和搜索。 |
| [`SandboxShellOperation`](sandbox/SandboxShellOperation.md) | 沙箱命令执行操作，支持 `executeCmd`、`executeCmdStream`、`executeCmdBackground` 及后台任务查询/终止。 |
| [`SandboxGateway`](sandbox/SandboxGateway.md) | 沙箱网关（`com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway`），负责 endpoint 获取、provider 调用路由和生命周期管理。 |

## 其他公开类型

以下类型位于 `sandbox` 或 `sandbox.gateway` / `sandbox.model` 子包，当前尚未提供独立 API 页面，可通过源码与对应测试了解细节：

- `SandboxPolicyService`：沙箱默认策略与单沙箱策略的查询/更新入口。
- `SandboxGatewayClient`（`sandbox.gateway`）、`SandboxGatewayClientMixin`、`SandboxGatewayClient`（旧版 `sandbox`）：按隔离键路由网关调用的客户端。
- `SandboxLifecycleProvider`：provider 生命周期扩展接口，提供 `describeSandbox`、`startSandbox`、`stopSandbox`、`restartSandbox` 和 `deleteSandbox`。
- `SandboxRunConfig`、`SandboxRegistry`、`SandboxRegistryBootstrap`：操作运行配置、launcher/provider 注册表与内置注册初始化。
- 模型类型（`sandbox.model`）：`SandboxPhase`、`SandboxInfo`、`SandboxBackgroundJob`、`SandboxBackgroundJobRequest`、`SandboxKillJobResult`、`SandboxPolicyUpdateRequest`。
- 网关记录与状态（`sandbox.gateway`）：`SandboxRecord`、`SandboxStatus`、`SandboxEndpoint`、`GatewayResponse`、`AbstractSandboxStore`、`InMemorySandboxStore`。

## 子包

| Package | Description |
| --- | --- |
| `sandbox.gateway` | 网关实现、客户端、生命周期接口与沙箱记录存储。 |
| `sandbox.launchers` | `SandboxLauncher`、`PreDeploymentLauncher` 与 `LaunchedSandbox`。 |
| `sandbox.model` | 沙箱阶段、信息、后台任务与策略请求模型。 |
| `sandbox.providers` | provider 抽象与 `aio` / `jiuwenbox` 的 fs、shell、code 实现。 |

## 说明

- `SANDBOX` 模式已有可用实现，不再是占位实现：`SandboxGateway` 在构造时注册内置 launcher `pre_deploy` 与内置 provider `aio`、`jiuwenbox`（各自提供 `fs`、`shell`、`code`）。
- `SandboxShellOperation`、`SandboxFsOperation`、`SandboxCodeOperation` 通过 `SandboxGatewayClientMixin` 按隔离键路由，不再直接抛出 `UnsupportedOperationException`。
- `SandboxGateway`、`SandboxLifecycleProvider`、JiuwenBox 适配的后台任务与策略管理相关测试：`SandboxGatewayTest`、`JiuwenBoxGatewayLifecycleTest`、`JiuwenBoxLifecycleTest`、`JiuwenBoxBackgroundJobTest`、`JiuwenBoxPolicyTest`、`SandboxLifecycleCompatibilityTest`。
