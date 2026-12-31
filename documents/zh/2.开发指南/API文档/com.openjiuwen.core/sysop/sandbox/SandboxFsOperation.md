# com.openjiuwen.core.sysop.sandbox.SandboxFsOperation

## 类 SandboxFsOperation

```java
public class SandboxFsOperation extends BaseFsOperation
```

沙箱模式下的文件系统操作，通过 `SandboxGateway` 将读写、流式读写、上传下载、目录列举和搜索请求路由到已注册的沙箱 provider（如 `aio`、`jiuwenbox`）。

## 常量

| 常量 | 说明 |
| --- | --- |
| `OP_DEF` | 操作定义：`opType = "fs"`、`OperationMode.SANDBOX`。类加载时自动注册到 `OperationRegistry`。 |

## 构造方法

| 签名 | 说明 |
| --- | --- |
| `public SandboxFsOperation(SandboxGatewayConfig config)` | 用网关配置构造，内部包装为 `SandboxRunConfig`。 |
| `public SandboxFsOperation(Object runConfig)` | 接受 `SandboxRunConfig` 或 `SandboxGatewayConfig`。 |
| `public SandboxFsOperation(String name, OperationMode mode, String description, Object runConfig)` | 自定义操作元信息。 |

## 方法

| 签名 | 说明 |
| --- | --- |
| `public List<ToolCard> listTools()` | 返回标准文件工具卡片，但会过滤掉宿主机传输类工具：`upload_file`、`upload_file_stream`、`download_file`、`download_file_stream`。 |
| `public CompletableFuture<ReadFileResult> readFile(String path, FileMode mode, Integer head, Integer tail, BaseFsProtocal.LineRange lineRange, String encoding, int chunkSize, Map<String, Object> options)` | 读取文件内容。`mode` 为空时默认 `TEXT`。 |
| `public Flow.Publisher<ReadFileStreamResult> readFileStream(...)` | 流式读取文件内容。 |
| `public CompletableFuture<WriteFileResult> writeFile(String path, String content, FileMode mode, boolean prependNewline, boolean appendNewline, boolean append, boolean createIfNotExist, String permissions, String encoding, Map<String, Object> options)` | 写入文本内容。 |
| `public CompletableFuture<WriteFileResult> writeFile(String path, byte[] content, FileMode mode, boolean prependNewline, boolean appendNewline, boolean append, boolean createIfNotExist, String permissions, String encoding, Map<String, Object> options)` | 写入字节内容。`mode` 为空时默认 `BYTES`。 |
| `public CompletableFuture<UploadFileResult> uploadFile(String localPath, String targetPath, boolean overwrite, boolean createParentDirs, boolean preservePermissions, int chunkSize, Map<String, Object> options)` | 将宿主机本地文件上传到沙箱目标路径。 |
| `public Flow.Publisher<UploadFileStreamResult> uploadFileStream(...)` | 流式上传文件。 |
| `public CompletableFuture<DownloadFileResult> downloadFile(String sourcePath, String localPath, boolean overwrite, boolean createParentDirs, boolean preservePermissions, int chunkSize, Map<String, Object> options)` | 将沙箱文件下载到宿主机本地路径。 |
| `public Flow.Publisher<DownloadFileStreamResult> downloadFileStream(...)` | 流式下载文件。 |
| `public CompletableFuture<ListFilesResult> listFiles(String path, boolean recursive, Integer maxDepth, SortBy sortBy, boolean sortDescending, List<String> fileTypes, Map<String, Object> options)` | 列出文件，`sortBy` 为空时默认 `NAME`。 |
| `public CompletableFuture<ListDirsResult> listDirectories(String path, boolean recursive, Integer maxDepth, SortBy sortBy, boolean sortDescending, Map<String, Object> options)` | 列出子目录。 |
| `public CompletableFuture<SearchFilesResult> searchFiles(String path, String pattern, List<String> excludePatterns)` | 按 glob 模式搜索文件并支持排除模式。 |

## 说明

- `listTools()` 不暴露 `upload_file`、`upload_file_stream`、`download_file`、`download_file_stream`，因为这些工具的 `localPath` 在 Agent 宿主机解析，暴露给模型会绕过沙箱隔离；受信任调用方仍可直接调用对应的 Java API。
- 目录列举结果中的目录标记来自 provider 归一化后的 `FileSystemItem.isDirectory`。JiuwenBox 服务端返回的目录字段名是 `is_directory`，provider 解析时会映射到该字段。
- 操作通过 `SandboxGatewayClientMixin` 按隔离键获取 `SandboxGatewayClient`，不同会话使用不同隔离键时不会共享同一个网关客户端。
- 所有文件操作以 `CompletableFuture` / `Flow.Publisher` 形式异步返回。

## 相关测试

- `SandboxFsOperationTest`
- `SandboxOperationTest`
- `SandboxStreamingOutputCapabilityTest`
- `SandboxSessionIsolationTest`
- `JiuwenBoxProvidersTest`
