# openjiuwen.core.foundation.llm 模型客户端配置

Java 对应包：`com.openjiuwen.core.foundation.llm`

本文说明 0.1.14 中模型客户端配置的对外字段。模型调用方通常通过 `ModelClientConfig` 配置连接信息，通过 `ModelRequestConfig` 配置单次模型请求的默认参数。

## ModelClientConfig

`ModelClientConfig` 用于描述模型服务连接方式，常用字段包括：

- `client_provider`：模型服务提供方，例如 `openai`、`openrouter`、`dashscope`、`siliconflow`。
- `api_key`：模型服务鉴权密钥。
- `api_base`：模型服务基础地址。
- `timeout`：连接和请求超时时间，单位为秒。
- `max_retries`：最大重试次数。
- `verify_ssl`：是否校验 HTTPS 证书。默认值为 `true`。
- `ssl_cert`：可选的自定义证书路径。
- `custom_headers`：附加 HTTP 头。
- `http_version`：可选的 HTTP 协议版本。
- `exclude_history_reasoning_content`：是否在请求中排除历史 assistant 消息的 `reasoning_content`（思考内容）。默认值为 `false`，即保持既有行为，把上下文中历史工具调用轮次的思考内容随请求回传给模型；配置为 `true` 后，带 `tool_calls` 的历史 assistant 消息不再携带 `reasoning_content` 字段，可降低多轮工具调用场景下的上下文占用与 token 消耗。该开关只影响对外请求，不影响当前轮模型返回的思考内容解析，也不影响上下文中思考内容的保存。

## http_version

`http_version` 用于指定模型客户端建连时优先使用的 HTTP 协议版本。当前支持：

- `HTTP_1_1`
- `HTTP/1.1`
- `1.1`
- `HTTP_2`
- `HTTP/2`
- `2`
- `2.0`

字段未配置时，客户端沿用 JDK `HttpClient` 的默认协议协商行为。该字段目前已接入 OpenAI、DashScope、SiliconFlow 等基于 Java `HttpClient` 的模型客户端。

示例：

```java
ModelClientConfig config = ModelClientConfig.builder()
        .clientProvider("openai")
        .apiKey("sk-xxx")
        .apiBase("https://api.openai.com/v1")
        .verifySsl(true)
        .httpVersion(ModelHttpVersion.HTTP_1_1)
        .excludeHistoryReasoningContent(true)
        .build();
```

JSON 配置示例：

```json
{
  "client_provider": "openai",
  "api_key": "sk-xxx",
  "api_base": "https://api.openai.com/v1",
  "verify_ssl": true,
  "http_version": "HTTP_1_1",
  "exclude_history_reasoning_content": true
}
```

## 历史思考内容回传开关

带思考能力的模型（如 DeepSeek-R1）会在 assistant 消息中返回 `reasoning_content`（思考内容）。多轮工具调用（ReAct 模式）时，每一轮的思考内容都会随消息保存进上下文，后续每轮请求默认原样回传给模型。

该行为由 `exclude_history_reasoning_content` 控制：

- 默认 `false`：保持与历史版本一致，历史思考内容随请求回传。部分模型服务依赖该字段做缓存命中或上下文连贯性，关闭前请确认所使用的模型服务行为。
- 配置 `true`：历史 assistant 消息不再携带 `reasoning_content`，随工具调用轮数增加的上下文与 token 消耗可显著降低。

反义别名 `include_history_reasoning_content`（默认 `true`）也可用于同一开关：配置为 `false` 等价于 `exclude_history_reasoning_content=true`。两个键同时出现时按逻辑或生效：任一键要求排除（`exclude_history_reasoning_content=true` 或 `include_history_reasoning_content=false`）即排除历史思考内容；显式 `include_history_reasoning_content=true` 不会覆盖 `exclude_history_reasoning_content=true`。

DeepSeek 客户端有协议要求：assistant 消息必须携带 `reasoning_content` 字段（可为空字符串）。排除开关只去除实际存储的思考内容，保留该空占位，因此对 DeepSeek 服务的请求格式不受影响。

该开关可通过 `ModelClientConfig` 的 builder、setter、JSON 反序列化以及 YAML/KV 配置源使用：

- `ModelConfigMapper.toClientConfig`：支持 `exclude_history_reasoning_content` / `excludeHistoryReasoningContent` 键。
- `LlmClientFactory`：支持上述两个键及 `include_history_reasoning_content` / `includeHistoryReasoningContent`。
- AgentTeams `ModelPoolEntry.metadata.client`：支持上述四个键。
- `BaseModelInfo.extraFields`（legacy Reasoner 路径）：在 extraFields 中写入 `exclude_history_reasoning_content` / `excludeHistoryReasoningContent` 或 `include_history_reasoning_content` / `includeHistoryReasoningContent` 键会被移入客户端配置并生效，不会泄漏进请求参数。

## SSL 配置语义

`verify_ssl=true` 表示启用 HTTPS 证书校验。未配置 `ssl_cert` 时，客户端使用 JVM 默认信任库；配置 `ssl_cert` 时，客户端尝试加载指定证书。

`verify_ssl=false` 会关闭证书校验，仅建议用于本地调试或受控测试环境。

证书校验开关不会改变 `api_base`。OpenAI 兼容客户端的请求与重试始终使用配置的地址，
不会因连接失败或 HTTP 错误自动将本地端口 `8088` 改为 `8090`。
使用本地 mock 时，应显式配置实际监听地址；鉴权失败应直接报告原始错误，
不能由另一个服务的响应掩盖。重试仍遵守 `max_retries` 和错误分类规则。

## BaseModelInfo

`BaseModelInfo` 同样支持 `http_version` 字段。该字段不会落入 `extraFields`，而是解析为强类型 `ModelHttpVersion`。

示例：

```json
{
  "model_name": "gpt-4o-mini",
  "api_base": "https://api.openai.com/v1",
  "api_key": "sk-xxx",
  "http_version": "2"
}
```

## ReActAgentConfig.configureModelClient

`ReActAgentConfig.configureModelClient` 新增带 `ModelHttpVersion` 的重载：

```java
new ReActAgentConfig().configureModelClient(
        "openai",
        "sk-xxx",
        "https://api.openai.com/v1",
        "gpt-4o-mini",
        true,
        ModelHttpVersion.HTTP_2
);
```

未传入 `ModelHttpVersion` 时，保持原有默认建连行为。
