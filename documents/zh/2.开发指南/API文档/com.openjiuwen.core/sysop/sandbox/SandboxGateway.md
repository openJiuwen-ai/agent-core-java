# com.openjiuwen.core.sysop.sandbox.gateway.SandboxGateway

## 类 SandboxGateway

```java
public class SandboxGateway
```

异步网关负责获取沙箱 endpoint、路由 Provider 调用和管理沙箱生命周期。
网关按完整隔离键保存沙箱记录，同一隔离键下的 `code`、`shell` 和 `fs` 分别缓存 Provider。
隔离键和物理 sandbox ID 独立，释放父会话不会同时移除以其 ID 开头的子会话。

## JiuwenBox 会话结束

通过默认网关使用 `pre_deploy`、`jiuwenbox` 和 `SESSION` 时，网关在首次使用时记录当前租户和会话。
会话 ID 取自 `LoggingUtils.getSessionId()`，隔离键须与 `SysOperation` 生成并解析的会话模板一致。
在最后一轮结束后等待释放完成。中断后还需恢复的会话应保留到恢复流程结束。

```java
Runner.release(sessionId).toCompletableFuture().join();
```

`Runner.release` 同时释放 Checkpointer 数据和匹配的沙箱。只需清理沙箱时可调用
`SandboxGateway.releaseSession(sessionId).join()`。两者都不会自动释放 `SYSTEM`、`CUSTOM`
或独立网关中的沙箱。直接使用自定义隔离键时，请在对应网关上调用
`releaseSandbox(isolationKey, onStop)` 并检查响应。

- 默认 `onStop=delete` 删除动态创建的物理沙箱并释放本地缓存。
- `keep` 释放网关记录和 Provider，保留物理沙箱。`pause` 保存暂停记录，后续获取时恢复。
- 会话和空闲自动清理对 `extra_params.sandbox_id` 或 `JIUWENBOX_SANDBOX_ID` 指定的固定沙箱使用
  `keep`，避免删除其他会话仍在使用的物理沙箱。显式调用 `releaseSandbox` 使用调用方传入的策略。
- JiuwenBox 默认复用一个 HTTP/1.1 客户端。沙箱 ID 和认证头仍由各自的 Provider 管理。
  通过 `_ojw_http_client` 注入的客户端优先使用，生命周期由注入方管理。

## 空闲回收和并发

`SandboxLauncherConfig.idleTtlSeconds` 默认未设置。需要在调用方未执行释放时自动回收，可设置正数秒值。
网关约每秒检查一次，以各隔离键自己的 TTL 和最近调用结束时间判断空闲，停载后仍能回收。
非正值保留创建沙箱时触发检查的行为。请为等待人工输入或恢复任务的会话留足时间。

释放时，同一隔离键的新请求等待在途调用和物理释放完成，其他隔离键可以继续工作。内置 JiuwenBox
流式操作等待生产者结束。重复显式释放返回未找到。取消返回的 future 不会中断已开始的清理。
释放失败时，在没有替代记录的情况下恢复原记录及 Provider，允许重试。

## 观测

`gateway.lifecycleStats()` 返回当前网关的不可变快照，包括绑定数 `bindings`、Provider 数
`providers`、正在释放的隔离键数 `pendingReleases`、累计释放成功数 `successes` 和失败数
`failures`。释放计数包含 `keep` 和 `pause`，不等于服务端物理删除次数。
