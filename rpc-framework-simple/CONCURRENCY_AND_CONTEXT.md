# 第一阶段（00）：同连接并发调度、有界线程池与 `RpcContext` 说明

本说明记录自基线 `fab496d`（JDK `25.0.2`、Maven `3.9.14`、Netty `4.2.17.Final`、Spring Framework `7.0.8`）起对服务端调度与调用上下文的改造事实、配置项与边界约定。

## 1. 同连接并发基线与改造对照

### 改造前基线（`fab496d`，未改生产代码）

改造前 `NettyRpcServerHandler` 通过 `Channel` 属性 `SERVICE_EXECUTOR_KEY` 将单条连接固定绑定到 `DefaultEventExecutorGroup` 的单个 `EventExecutor`（单线程）。在单条真实 Netty `Channel`（客户端 `dc2fa319` / 服务端 `721e2cdb`）上复现：

- **同步调用组**：A 进入业务方法后停在闩锁，B 确认已送达服务端 IO 线程（`multiThreadIoEventLoopGroup-3-1`），但直到 `release-A` 放行并退出后，B 才在同一业务线程 `baseline-service-handler-0` 上进入并返回：
  ```text
  io-received:A@multiThreadIoEventLoopGroup-3-1
  -> service-enter:A@baseline-service-handler-0
  -> io-received:B@multiThreadIoEventLoopGroup-3-1
  -> release-A
  -> service-exit:A@baseline-service-handler-0
  -> service-enter:B@baseline-service-handler-0
  -> service-exit:B@baseline-service-handler-0
  ```
- **异步对照组（快速返回 `CompletionStage`）**：`asyncA` 释放 `baseline-service-handler-0` 后，B 在 `complete-asyncA` 之前进入并返回：
  ```text
  io-received:asyncA@multiThreadIoEventLoopGroup-3-1
  -> service-enter:asyncA@baseline-service-handler-0
  -> service-return-stage:asyncA@baseline-service-handler-0
  -> io-received:B@multiThreadIoEventLoopGroup-3-1
  -> service-enter:B@baseline-service-handler-0
  -> service-exit:B@baseline-service-handler-0
  -> complete-asyncA
  ```

### 改造后复测（共享有界业务线程池）

在同一客户端 `Channel`（`99bc0506`）上，同步调用 A 阻塞于 `netty-rpc-business-0` 期间，同步调用 B 在 `netty-rpc-business-1` 并发进入、退出并先返回（校验两个 `requestId` 与结果），异步对照组继续保持重叠：

```text
service-enter:A@netty-rpc-business-0
-> service-enter:B@netty-rpc-business-1
-> service-exit:B@netty-rpc-business-1
-> release-A
-> service-exit:A@netty-rpc-business-0
```

## 2. 有界业务线程池配置与并发契约

配置类：`github.javaguide.config.RpcServerExecutorConfig`（支持 `rpc.properties` 与 JVM 系统属性，系统属性优先）：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `rpc.server.executor.core-pool-size` | `max(4, cpus * 2)` | 核心业务线程数（正整数） |
| `rpc.server.executor.max-pool-size` | `max(core, cpus * 4)` | 最大业务线程数（`>= core`） |
| `rpc.server.executor.queue-capacity` | `256` | `ArrayBlockingQueue` 有界队列容量（正整数） |
| `rpc.server.executor.keep-alive-seconds` | `60` | 空闲非核心线程存活秒数（`>= 0`） |
| `rpc.server.executor.shutdown-timeout-seconds` | `10` | 关闭时优雅排空等待秒数（正整数） |

关键约定：
- **拒绝策略**：固定使用 `ThreadPoolExecutor.AbortPolicy`，禁止 `CallerRunsPolicy` 或业务回落 Netty IO 线程。拒绝时由 IO 线程直接回复带原 `requestId`（与原 wire `requestId`）的 `RpcStatusCode.RESOURCE_EXHAUSTED`，不断开连接，池释放后可立即恢复。
- **心跳畅通**：`HEARTBEAT_REQUEST_TYPE` 直接在 Netty IO 线程回复 `PONG`，不受业务线程池饱和影响。
- **所有权与关闭顺序**：每次启动创建独立 `RunningInstance`，仅释放本次启动拥有的资源；`startLocal` 仅允许回环地址并直接绑定已校验的 `InetAddress`。关闭顺序为：注册中心清理（失败不阻断本地释放）→ 关闭监听通道 → 关闭 `bossGroup` → 优雅排空/关闭业务线程池 → 关闭 `workerGroup`。
- **并发与有序性**：同连接上的独立请求在共享业务线程池中并发执行，**允许乱序返回**；需要严格顺序的业务必须由调用方串接或按业务键协调。

## 3. 调用上下文（`RpcContext`）边界

类位置：`github.javaguide.context.RpcContext`（位于 `rpc-framework-common`）。

- **字段来源与生命周期（仅本 JVM 局部有效）**：
  - `requestId`：客户端由 `RpcClientProxy` 每次调用独立生成；服务端由 `NettyRpcServerHandler` / `SocketRpcRequestHandlerRunnable` 从 `RpcRequest.getRequestId()` 绑定（`forServerRequest` 始终全新创建，不继承复用线程残留值）。
  - `traceId` / `spanId`、`budget`（`CallBudget`）、`principal`：仅在本地进程内流转；嵌套客户端调用通过 `forClientCall` 继承本地链路、预算与主体并替换新 `requestId`。
- **协议与安全边界**：
  - 普通 RPC 请求、响应和心跳的格式保持不变。客户端的 `RpcContext.principal` 不参与序列化，框架也不提供远程取消。
  - 本机 Netty 客户端可通过 `withLocalCredential` 给代理绑定凭证。仅回环连接可发送类型为 5 的 `CredentialedRequest`，其中包含凭证与原始 `RpcRequest`。使用该类型需要两端都支持它。
  - `startLocal(host, port, authenticate)` 配置验证函数后，每个业务请求均需认证。凭证无效或验证异常返回 `UNAUTHENTICATED`，通过后由服务端创建带有已验证主体的上下文。身份不保存在 Channel 上，未配置验证函数的服务也会拒绝带凭证的消息。
  - `toString()` 不输出 `principal` 与 `attributes`。
- **跨线程与作用域约束**：
  - `Scope.close()` 强制校验原线程归属与严格 LIFO 嵌套顺序，避免跨线程或乱序关闭误恢复主体。
  - 跨线程任务须通过 `wrapRunnable`、`wrapCallable`、`wrapSupplier`、`wrapBiConsumer`、`wrapExecutor`、`wrapCurrent` 或 `contextPropagatingExecutor` 显式捕获并在退出时恢复前值。
