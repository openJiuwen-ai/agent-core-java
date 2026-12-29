# com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway

## 类 SandboxGateway

```java
public class SandboxGateway
```

负责获取沙箱 endpoint、路由 provider 调用和管理沙箱生命周期的异步网关。

## 构造方法

| 签名 | 说明 |
| --- | --- |
| `public SandboxGateway()` | 使用默认 `GatewayConfig` 和 `InMemorySandboxStore` 构造。 |
| `public SandboxGateway(GatewayConfig config)` | 使用指定网关配置构造。 |
| 包内可见 `SandboxGateway(GatewayConfig config, AbstractSandboxStore store)` | 供测试注入自定义记录存储。 |

构造时会注册内置 launcher 与 provider：

- launcher：`pre_deploy` → `PreDeploymentLauncher`。
- provider：`aio`、`jiuwenbox` 各自的 `fs`、`shell`、`code` 实现（`AioFsProvider`/`AioShellProvider`/`AioCodeProvider`、`JiuwenBoxFsProvider`/`JiuwenBoxShellProvider`/`JiuwenBoxCodeProvider`）。

## 方法

| 签名 | 说明 |
| --- | --- |
| `public static synchronized SandboxGateway getInstance(GatewayConfig config)` | 返回进程级单例网关，首次调用时用给定配置创建。 |
| `public CompletableFuture<GatewayResponse> handleRequest(SandboxGatewayConfig config, GatewayInvokeRequest request)` | 按 `request.isolationKey` 获取或创建 provider，路由非流式操作；异常会转换为错误的 `GatewayResponse`。 |
| `public CompletableFuture<Flow.Publisher<?>> handleStreamRequest(SandboxGatewayConfig config, GatewayInvokeRequest request)` | 路由流式操作，返回流式 `Flow.Publisher`。 |
| `public CompletableFuture<GatewayResponse> getSandbox(SandboxCreateRequest request)` | 按请求中的配置与隔离键获取或创建沙箱，返回包含 `SandboxEndpoint` 数据的响应。 |
| `public CompletableFuture<GatewayResponse> releaseSandbox(String isolationKey, String onStop)` | 释放隔离键对应的沙箱，`onStop` 支持 `delete`、`pause`、`keep` 等策略。 |
| `public CompletableFuture<Void> pauseSandbox(SandboxRecord record)` | 暂停指定沙箱记录：优先调用生命周期 provider 的 `stopSandbox`，否则交给 launcher 的 `pause`。 |
| `public CompletableFuture<Void> deleteSandbox(SandboxRecord record)` | 删除指定沙箱记录：有物理 ID 时优先通过生命周期 provider 删除并清理 provider 缓存，否则交给 launcher 的 `delete`。 |
| `public CompletableFuture<SandboxEndpoint> getEndpoint(SandboxGatewayConfig config, String isolationKey)` | 获取或创建沙箱并返回 `SandboxEndpoint(baseUrl, sandboxId)`。 |

## 生命周期语义

- `getSandbox` / `getEndpoint` 按隔离键获取或创建沙箱；隔离键与 provider 的物理 sandbox ID 独立。
- `releaseSandbox` 开始时摘除记录及对应 provider 缓存。同一隔离键的新请求等待物理释放完成，释放期间的重复释放返回未找到，其他隔离键不受影响。
- 删除成功后不会再次按隔离键删除记录；暂停成功后保存 `PAUSED` 状态，后续获取会恢复该沙箱。
- 释放失败时，在没有替代记录的情况下恢复原记录及 provider 缓存，允许调用方重试。取消返回的 future 不会中断已经开始的释放清理。
- 实现了 `SandboxLifecycleProvider` 的 provider（如 JiuwenBox 适配）可通过 `describeSandbox`、`startSandbox`、`stopSandbox`、`restartSandbox` 上报和切换沙箱阶段；网关在暂停、删除和阶段恢复时调用这些能力。

## 相关测试

- `SandboxGatewayTest`
- `SandboxGatewayCompatibilityTest`
- `SandboxGatewayConcurrencyRaceTest`
- `JiuwenBoxGatewayLifecycleTest`
- `SandboxLifecycleCompatibilityTest`
