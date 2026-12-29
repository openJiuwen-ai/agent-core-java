# config

`com.openjiuwen.core.sysop.config` 提供本地执行、沙箱网关、沙箱启动器与隔离策略使用的配置对象。

## 类型

| Type | Description |
| --- | --- |
| [`LocalWorkConfig`](config/LocalWorkConfig.md) | 描述本地执行的工作目录和命令白名单。 |
| [`SandboxGatewayConfig`](config/SandboxGatewayConfig.md) | 描述沙箱隔离粒度、launcher、超时、网关地址、通用参数和鉴权信息。 |
| `SandboxIsolationConfig` | 描述隔离键命名策略：`containerScope`（默认 `SESSION`）、`customId`、`prefix`。 |
| `ContainerScope` | 容器隔离粒度枚举：`SYSTEM`、`SESSION`、`CUSTOM`，JSON 值为小写字符串，非法值回退为 `SESSION`。 |
| `SandboxLauncherConfig` | 描述 launcher 选择与生命周期策略：`launcherType`、`gatewayUrl`、`sandboxType`、`onStop`、`idleTtlSeconds`、`extraParams`、`baseUrl`。 |
| `PreDeployLauncherConfig` | 继承 `SandboxLauncherConfig` 的预部署配置，默认 `launcherType = "pre_deploy"`、`sandboxType = "aio"`。 |
| `SandboxCreateRequest` | 沙箱创建请求模型，包含 `isolationKey` 和 `SandboxGatewayConfig`。 |
| `GatewayConfig` | 网关配置模型（对应 Python `sys_operation/config.py` 中的 `GatewayConfig`）。 |
| `GatewayInvokeRequest` | 网关全链路调用的请求模型，包含 `opType`、`method`、`isolationKey` 等字段。 |
| `GatewayStoreConfig` | 网关存储配置模型，如 `redisUrl`。 |

## 说明

- 这些 DTO 都依赖 Lombok 生成访问器和构建器，字段表只记录源码中显式声明的字段。
- `SandboxGatewayConfig` 及其嵌套配置会序列化为 snake_case JSON（如 `launcher_config`、`timeout_seconds`），并对鉴权字段做日志脱敏。
- `LocalWorkConfigTest` 验证了本地配置的默认白名单和构建器行为；`SandboxGatewayConfigCompatibilityTest` 验证了沙箱配置兼容层。
