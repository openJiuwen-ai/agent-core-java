# com.openjiuwen.core.sysop.BaseShellOperation

## 类 BaseShellOperation

```java
public abstract class BaseShellOperation extends BaseOperation
```

`BaseShellOperation` 是命令执行能力的抽象基类，约定了命令执行、流式输出和后台任务三套公开接口，并默认把它们注册为标准工具。

## 方法

| 签名 | 说明 |
| --- | --- |
| `public List<ToolCard> listTools()` | 返回 `execute_cmd`、`execute_cmd_stream`、`execute_cmd_background` 三个标准工具卡片。 |
| `public abstract CompletableFuture<ExecuteCmdResult> executeCmd(String command, String cwd, Integer timeout, Map<String, String> environment, Map<String, Object> options, ShellType shellType)` | 异步执行 shell 命令并返回完整结果。 |
| `public ExecuteCmdResult executeCmd(String command, String cwd, int timeout, Map<String, String> environment, Map<String, Object> options)` | 兼容旧调用方的同步重载，内部以 `shellType = null` 调用抽象方法并 `join()`。 |
| `public Flow.Publisher<ExecuteCmdStreamResult> executeCmdStream(String command, String cwd, Integer timeout, Map<String, String> environment, Map<String, Object> options, ShellType shellType)` | 流式执行 shell 命令，默认返回 `null`，由具体实现覆盖。 |
| `public abstract CompletableFuture<ExecuteCmdBackgroundResult> executeCmdBackground(String command, String cwd, Map<String, String> environment, double grace, ShellType shellType)` | 启动后台命令并返回后台任务结果（包含 `jobId`）。 |

## 枚举 ShellType

| 枚举值 | JSON 值 | 说明 |
| --- | --- | --- |
| `AUTO` | `auto` | 自动选择 shell，`null` 或非法字符串回退到该值。 |
| `CMD` | `cmd` | Windows 命令提示符。 |
| `POWERSHELL` | `powershell` | PowerShell。 |
| `BASH` | `bash` | Bash。 |
| `SH` | `sh` | POSIX sh。 |

## 相关测试

- `LocalShellOperationTest`
- `SandboxShellOperationTest`
- `SandboxOperationTest`
