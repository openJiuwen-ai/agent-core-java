# com.openjiuwen.core.sysop.sandbox.SandboxCodeOperation

## 类 SandboxCodeOperation

```java
public class SandboxCodeOperation extends BaseCodeOperation
```

沙箱模式下的代码执行操作，通过 `SandboxGateway` 将代码执行请求路由到已注册的沙箱 provider（如 `aio`、`jiuwenbox`）。

## 常量

| 常量 | 说明 |
| --- | --- |
| `OP_DEF` | 操作定义：`opType = "code"`、`OperationMode.SANDBOX`。类加载时自动注册到 `OperationRegistry`。 |

## 构造方法

| 签名 | 说明 |
| --- | --- |
| `public SandboxCodeOperation(SandboxGatewayConfig config)` | 用网关配置构造，内部包装为 `SandboxRunConfig`。 |
| `public SandboxCodeOperation(Object runConfig)` | 接受 `SandboxRunConfig` 或 `SandboxGatewayConfig`。 |
| `public SandboxCodeOperation(String name, OperationMode mode, String description, Object runConfig)` | 自定义操作元信息。 |

## 方法

| 签名 | 说明 |
| --- | --- |
| `public CompletableFuture<ExecuteCodeResult> executeCode(String code, CodeLanguage language, int timeout, Map<String, String> environment, String cwd, Map<String, Object> options)` | 在沙箱中执行代码并返回结果。`language` 为空时默认 `PYTHON`。 |
| `public Flow.Publisher<ExecuteCodeStreamResult> executeCodeStream(String code, CodeLanguage language, int timeout, Map<String, String> environment, String cwd, Map<String, Object> options)` | 流式执行代码并返回输出 chunk。 |

## 说明

- 操作通过 `SandboxGatewayClientMixin` 按隔离键获取 `SandboxGatewayClient`，再由 `SandboxGateway` 路由到对应 provider。
- 具体支持的代码语言和执行行为由对应 provider 决定。

## 相关测试

- `SandboxCodeOperationTest`
- `SandboxCodeOperationPythonParityTest`
- `SandboxOperationTest`
