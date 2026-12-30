# com.openjiuwen.core.sysop.sandbox.SandboxShellOperation

## 类 SandboxShellOperation

```java
public class SandboxShellOperation extends BaseShellOperation
```

沙箱模式下的 shell 命令执行操作，通过 `SandboxGateway` 将命令执行、流式输出和后台任务请求路由到已注册的沙箱 provider（如 `aio`、`jiuwenbox`）。

## 常量

| 常量 | 说明 |
| --- | --- |
| `OP_DEF` | 操作定义：`opType = "shell"`、`OperationMode.SANDBOX`。类加载时自动注册到 `OperationRegistry`。 |

## 构造方法

| 签名 | 说明 |
| --- | --- |
| `public SandboxShellOperation(SandboxGatewayConfig config)` | 用网关配置构造，内部包装为 `SandboxRunConfig`。 |
| `public SandboxShellOperation(Object runConfig)` | 接受 `SandboxRunConfig` 或 `SandboxGatewayConfig`。 |
| `public SandboxShellOperation(String name, OperationMode mode, String description, Object runConfig)` | 自定义操作元信息。 |

## 方法

| 签名 | 说明 |
| --- | --- |
| `public CompletableFuture<ExecuteCmdResult> executeCmd(String command, String cwd, Integer timeout, Map<String, String> environment, Map<String, Object> options, ShellType shellType)` | 执行 shell 命令并返回完整结果。 |
| `public Flow.Publisher<ExecuteCmdStreamResult> executeCmdStream(String command, String cwd, Integer timeout, Map<String, String> environment, Map<String, Object> options, ShellType shellType)` | 流式执行 shell 命令。 |
| `public CompletableFuture<ExecuteCmdBackgroundResult> executeCmdBackground(String command, String cwd, Map<String, String> environment, double grace, ShellType shellType)` | 启动后台命令，结果中的 `data.jobId` 为后台任务 ID。 |
| `public CompletableFuture<SandboxBackgroundJob> getBackgroundJob(String jobId)` | 查询指定后台任务状态（`@since 0.1.19`）。 |
| `public CompletableFuture<List<SandboxBackgroundJob>> listBackgroundJobs(boolean isRunningOnly)` | 列出当前沙箱的后台任务，`isRunningOnly` 为 `true` 时仅返回运行中的任务（`@since 0.1.19`）。 |
| `public CompletableFuture<SandboxKillJobResult> killBackgroundJob(String jobId, int signal)` | 终止后台任务，`signal` 非正数时默认使用 15（`@since 0.1.19`）。 |

## 说明

- 操作通过 `SandboxGatewayClientMixin` 按隔离键获取 `SandboxGatewayClient`，再由 `SandboxGateway` 路由到对应 provider。
- `executeCmdBackground` 的 `grace` 参数沿用公共 shell 契约：本地 provider 用它做启动后早期失败检测；沙箱后端没有等价握手，当前在沙箱模式下忽略 `grace`，不会限制后台任务运行时长。
- `shellType` 为 `null` 时按 `ShellType.AUTO` 处理。
- 后台任务的查询与终止依赖后端能力，具体支持情况由对应 provider 决定。

## 相关测试

- `SandboxOperationTest`
- `SandboxShellOperationTest`
- `SandboxStreamingOutputCapabilityTest`
- `SandboxSessionIsolationTest`
- `JiuwenBoxBackgroundJobTest`
